package com.omni.bridge

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.omni.bridge.ui.OmniSyncAppUI
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.theme.BridgeTheme
import com.omni.bridge.ui.theme.resolveUseDarkTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

enum class ShareInboxDestination {
    SAVE_TO_DOWNLOADS,
    SEND_TO_MY_DEVICES,
    SHARE_IN_MY_CIRCLE
}

data class ShareInboxItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String? = null,
    val sizeBytes: Long = -1L,
    val destination: ShareInboxDestination = ShareInboxDestination.SEND_TO_MY_DEVICES
)

class MainActivity : ComponentActivity() {
    private val pendingSharedUris = MutableStateFlow<List<Uri>>(emptyList())
    private val pendingShareInboxItems = MutableStateFlow<List<ShareInboxItem>>(emptyList())
    private val pendingSharedText = MutableStateFlow<String>("")
    private val pendingOpenQuickShare = MutableStateFlow(false)
    private val pendingOpenStudioVideo = MutableStateFlow(false)

    private val shutdownReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == ACTION_FINISH_FOR_SHUTDOWN) {
                runCatching { finishAndRemoveTask() }
                runCatching { finishAffinity() }
            }
        }
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        extractSharedUrisAsync(intent)
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            shutdownReceiver,
            android.content.IntentFilter(ACTION_FINISH_FOR_SHUTDOWN),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            enableEdgeToEdge()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(
                    lightScrim = AndroidColor.parseColor("#FFF8F9FA"),
                    darkScrim = AndroidColor.parseColor("#FF121216")
                ),
                navigationBarStyle = SystemBarStyle.auto(
                    lightScrim = AndroidColor.parseColor("#FFF8F9FA"),
                    darkScrim = AndroidColor.parseColor("#FF121216")
                )
            )
        } else {
            // Android 8 / 8.1 (API 26–27): avoid translucent edge-to-edge inset relayout flicker
            // near the notification panel and 3-button navigation bar.
            WindowCompat.setDecorFitsSystemWindows(window, true)
            val nightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val barColor = if (nightMode) {
                AndroidColor.parseColor("#FF121216")
            } else {
                AndroidColor.parseColor("#FFF8F9FA")
            }
            @Suppress("DEPRECATION")
            window.statusBarColor = barColor
            @Suppress("DEPRECATION")
            window.navigationBarColor = barColor
        }
        if (isInMultiWindowMode) {
            WindowCompat.setDecorFitsSystemWindows(window, true)
        }
        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val bridgeViewModel: BridgeViewModel = viewModel()
            val uiState by bridgeViewModel.uiState.collectAsStateWithLifecycle()
            val sharedUris by pendingSharedUris.collectAsStateWithLifecycle()
            val shareInboxItems by pendingShareInboxItems.collectAsStateWithLifecycle()
            val sharedText by pendingSharedText.collectAsStateWithLifecycle()
            val openQuickShareNow by pendingOpenQuickShare.collectAsStateWithLifecycle()
            val openStudioVideoNow by pendingOpenStudioVideo.collectAsStateWithLifecycle()
            val lifecycleOwner = LocalLifecycleOwner.current
            val useDarkTheme = resolveUseDarkTheme(uiState.themeMode)

            LaunchedEffect(useDarkTheme) {
                val insetsController = WindowCompat.getInsetsController(window, window.decorView)
                insetsController.isAppearanceLightStatusBars = !useDarkTheme
                insetsController.isAppearanceLightNavigationBars = !useDarkTheme
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                        WindowCompat.setDecorFitsSystemWindows(window, true)
                    }
                    @Suppress("DEPRECATION")
                    window.statusBarColor = if (useDarkTheme) {
                        AndroidColor.parseColor("#FF121216")
                    } else {
                        AndroidColor.parseColor("#FFF8F9FA")
                    }
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = if (useDarkTheme) {
                        AndroidColor.parseColor("#FF121216")
                    } else {
                        AndroidColor.parseColor("#FFF8F9FA")
                    }
                }
                if (isInMultiWindowMode) {
                    WindowCompat.setDecorFitsSystemWindows(window, true)
                }
            }

            LaunchedEffect(sharedUris, shareInboxItems, sharedText) {
                val effectiveUris = sharedUris.ifEmpty { shareInboxItems.map { it.uri } }
                if (effectiveUris.isNotEmpty() || sharedText.isNotBlank()) {
                    bridgeViewModel.onExternalShareReceived(effectiveUris, sharedText)
                    pendingSharedUris.value = emptyList()
                    pendingShareInboxItems.value = emptyList()
                    pendingSharedText.value = ""
                }
            }

            LaunchedEffect(openQuickShareNow) {
                if (openQuickShareNow) {
                    bridgeViewModel.openQuickShareSheet()
                    pendingOpenQuickShare.value = false
                }
            }

            LaunchedEffect(openStudioVideoNow) {
                if (openStudioVideoNow) {
                    bridgeViewModel.requestOpenStudioVideoTab()
                    pendingOpenStudioVideo.value = false
                }
            }

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            bridgeViewModel.setAppForegroundState(true)
                            lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                bridgeViewModel.refreshSystemStatus()
                            }
                        }
                        Lifecycle.Event.ON_PAUSE -> {
                            bridgeViewModel.setAppForegroundState(false)
                        }
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            BridgeTheme(
                themeMode = uiState.themeMode,
                fontPreset = uiState.fontPreset,
                dynamicColor = uiState.dynamicColor,
                materialPalette = uiState.materialPalette
            ) {
                OmniSyncAppUI(
                    windowSizeClass = windowSizeClass,
                    viewModel = bridgeViewModel
                )
            }
        }
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev != null &&
            ev.actionMasked == android.view.MotionEvent.ACTION_BUTTON_PRESS &&
            ev.actionButton == android.view.MotionEvent.BUTTON_BACK
        ) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_UP) {
            val isAltLeft = event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && event.isAltPressed
            val isEsc = event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE
            if (isAltLeft || isEsc) {
                onBackPressedDispatcher.onBackPressed()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(shutdownReceiver) }
        super.onDestroy()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        WindowCompat.setDecorFitsSystemWindows(window, isInMultiWindowMode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedUrisAsync(intent)
    }

    private fun extractSharedUrisAsync(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_STUDIO_VIDEO, false)) {
            pendingOpenStudioVideo.value = true
            intent.removeExtra(EXTRA_OPEN_STUDIO_VIDEO)
        }
        val forwardFilePath = intent.getStringExtra(EXTRA_FORWARD_FILE_PATH)?.takeIf { it.isNotBlank() }
        if (forwardFilePath != null) {
            intent.removeExtra(EXTRA_FORWARD_FILE_PATH)
            intent.removeExtra(EXTRA_FORWARD_FILE_NAME)
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_QUICK_SHARE, false)) {
            pendingOpenQuickShare.value = true
            intent.removeExtra(EXTRA_OPEN_QUICK_SHARE)
        }

        val action = intent.action
        if (action == android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED ||
            action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED
        ) {
            (applicationContext as? BridgeApplication)?.usbTransferCoordinator?.refreshRole(intent)
            return
        }
        val singleUri = if (action == Intent.ACTION_SEND) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        } else {
            null
        }
        val sharedText = if (action == Intent.ACTION_SEND) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val multipleUris = if (action == Intent.ACTION_SEND_MULTIPLE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
        } else {
            null
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val collectedUris = mutableListOf<Uri>()
            if (forwardFilePath != null) {
                val file = File(forwardFilePath)
                if (file.exists() && file.isFile) {
                    val shareUri = runCatching {
                        FileProvider.getUriForFile(
                            this@MainActivity,
                            "$packageName.fileprovider",
                            file
                        )
                    }.getOrElse { Uri.fromFile(file) }
                    collectedUris += shareUri
                } else {
                    pendingOpenQuickShare.value = true
                }
            }
            if (singleUri != null) {
                collectedUris += singleUri
            }
            if (!multipleUris.isNullOrEmpty()) {
                collectedUris += multipleUris
            }

            if (collectedUris.isNotEmpty()) {
                val inboxItems = collectedUris.map { uri -> resolveShareInboxItem(uri) }
                pendingShareInboxItems.value = inboxItems
                pendingSharedUris.value = collectedUris
            }
            if (sharedText.isNotBlank()) {
                pendingSharedText.value = sharedText
            }
        }
    }

    private fun resolveShareInboxItem(uri: Uri): ShareInboxItem {
        var displayName = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "Shared file"
        var sizeBytes = -1L
        val mimeType = runCatching { contentResolver.getType(uri) }.getOrNull()
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return ShareInboxItem(
            uri = uri,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            destination = ShareInboxDestination.SEND_TO_MY_DEVICES
        )
    }

    companion object {
        const val ACTION_FINISH_FOR_SHUTDOWN = "com.omni.bridge.action.FINISH_FOR_SHUTDOWN"
        const val EXTRA_OPEN_QUICK_SHARE = "com.omni.bridge.extra.OPEN_QUICK_SHARE"
        const val EXTRA_FORWARD_FILE_PATH = "com.omni.bridge.extra.FORWARD_FILE_PATH"
        const val EXTRA_FORWARD_FILE_NAME = "com.omni.bridge.extra.FORWARD_FILE_NAME"
        const val EXTRA_OPEN_STUDIO_VIDEO = "com.omni.bridge.extra.OPEN_STUDIO_VIDEO"
    }
}
