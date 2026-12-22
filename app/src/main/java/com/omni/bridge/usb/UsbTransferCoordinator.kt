package com.omni.bridge.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.omni.bridge.diagnostics.BugReportCategory
import com.omni.bridge.diagnostics.BugReportLevel
import com.omni.bridge.diagnostics.BugReportRecorder
import com.omni.bridge.security.LinkSeal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.ServerSocket
import java.util.UUID

data class UsbBridgeUiState(
    val mode: WiredUsbRoleMode = WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED,
    val ethernetInterface: String? = null,
    val ethernetAddresses: List<String> = emptyList(),
    val endpointLabel: String? = null,
    val isChargeOnlyCable: Boolean = false,
    val isTransferring: Boolean = false,
    val isListening: Boolean = false,
    val listenPort: Int = UsbTransferCoordinator.DEFAULT_NCM_PORT,
    val telemetry: UsbTransferTelemetry? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

/**
 * Coordinates live wired USB detection (USB NCM Ethernet, Host AOA, Accessory AOA, charge-only)
 * and 20 GB+ streaming transfers via [Usb20GbTransferEngine] and [WiredUsbRoleAdapter].
 */
class UsbTransferCoordinator(
    private val context: Context,
    private val roleAdapter: WiredUsbRoleAdapter = WiredUsbRoleAdapter(context),
    private val engine: Usb20GbTransferEngine = Usb20GbTransferEngine()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val usbAttachSignals = MutableSharedFlow<WiredUsbRoleMode>(extraBufferCapacity = 8)

    private val _state = MutableStateFlow(UsbBridgeUiState())
    val state: StateFlow<UsbBridgeUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeServerSocket: ServerSocket? = null

    @Volatile
    private var activeUsbLink: WiredUsbLink? = null

    init {
        scope.launch {
            if (activeJob?.isActive != true && !_state.value.isTransferring) {
                cleanupStaleStageFiles()
            }
        }
    }

    fun refreshRole(intent: Intent? = null) {
        scope.launch {
            val detection = runCatching { roleAdapter.detectRole(intent) }.getOrNull() ?: return@launch
            val endpoint = when (detection.mode) {
                WiredUsbRoleMode.USB_ETHERNET_NCM -> detection.ethernetInterfaceName
                WiredUsbRoleMode.USB_ACCESSORY_AOA -> detection.accessory?.model?.ifBlank { "USB Accessory" }
                WiredUsbRoleMode.USB_HOST_AOA -> detection.hostDevice?.productName?.ifBlank {
                    detection.hostDevice.deviceName
                }
                WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED -> null
            }
            _state.update {
                it.copy(
                    mode = detection.mode,
                    ethernetInterface = detection.ethernetInterfaceName,
                    ethernetAddresses = detection.ethernetAddresses,
                    endpointLabel = endpoint,
                    isChargeOnlyCable = detection.isChargeOnlyCable,
                    errorMessage = when {
                        detection.isChargeOnlyCable -> CHARGE_ONLY_ERROR_MESSAGE
                        it.errorMessage == CHARGE_ONLY_ERROR_MESSAGE -> null
                        else -> it.errorMessage
                    }
                )
            }
            if (intent != null) {
                usbAttachSignals.tryEmit(detection.mode)
            }
            BugReportRecorder.record(
                level = if (detection.isChargeOnlyCable) {
                    BugReportLevel.WARNING
                } else {
                    BugReportLevel.BACKGROUND
                },
                category = BugReportCategory.USB,
                feature = "UsbTransferCoordinator",
                summary = "USB role: ${detection.mode.name}" + if (detection.isChargeOnlyCable) " (charge-only)" else ""
            )
        }
    }

    fun sendUri(
        sourceUri: Uri,
        targetNcmHost: String = "",
        ncmPort: Int = DEFAULT_NCM_PORT,
        linkSealFactory: (() -> LinkSeal)? = null
    ) {
        if (activeJob?.isActive == true) {
            _state.update { it.copy(errorMessage = "Transfer already active") }
            return
        }
        val sessionId = UUID.randomUUID().toString().take(8)
        activeJob = scope.launch {
            _state.update {
                it.copy(
                    isTransferring = true,
                    isListening = false,
                    telemetry = null,
                    statusMessage = "Preparing USB transfer...",
                    errorMessage = null
                )
            }
            var tempFile: File? = null
            try {
                val detection = roleAdapter.detectRole()
                val displayName = queryDisplayName(sourceUri) ?: "usb_transfer_${sessionId}.bin"
                val resolvedFile = resolveLocalFile(sourceUri) ?: run {
                    _state.update { it.copy(statusMessage = "Staging $displayName...") }
                    stageUriToCache(sourceUri, displayName).also { tempFile = it }
                }

                when (detection.mode) {
                    WiredUsbRoleMode.USB_ETHERNET_NCM -> {
                        val host = targetNcmHost.trim()
                        if (host.isEmpty()) {
                            throw IOException("Enter peer USB IP address first")
                        }
                        _state.update { it.copy(statusMessage = "Sending $displayName over USB NCM...") }
                        val result = engine.sendFileParallelNcmTcp(
                            host = host,
                            port = ncmPort.coerceIn(1024, 65535),
                            sourceFile = resolvedFile,
                            sessionId = sessionId,
                            linkSealFactory = linkSealFactory,
                            scope = this,
                            onTelemetry = { snap ->
                                _state.update { s -> s.copy(telemetry = snap) }
                            }
                        )
                        BugReportRecorder.record(
                            level = BugReportLevel.ACTIVITY,
                            category = BugReportCategory.USB,
                            feature = "UsbTransferCoordinator.send",
                            summary = "USB NCM send completed",
                            detail = "bytes=${result.bytesTransferred} total=${result.totalBytes} resumedFrom=${result.resumedFromOffset}"
                        )
                        _state.update {
                            it.copy(
                                isTransferring = false,
                                statusMessage = "Sent ${result.fileName}",
                                errorMessage = null
                            )
                        }
                    }

                    WiredUsbRoleMode.USB_HOST_AOA,
                    WiredUsbRoleMode.USB_ACCESSORY_AOA -> {
                        val link = openOrAwaitAoaUsbLink(detection)
                        activeUsbLink = link
                        _state.update { it.copy(statusMessage = "Sending $displayName over USB AOA...") }
                        val result = link.use { usb ->
                            engine.sendFileOverUsbLink(
                                link = usb,
                                sourceFile = resolvedFile,
                                sessionId = sessionId,
                                linkSeal = linkSealFactory?.invoke(),
                                scope = this,
                                onTelemetry = { snap ->
                                    _state.update { s -> s.copy(telemetry = snap) }
                                }
                            )
                        }
                        BugReportRecorder.record(
                            level = BugReportLevel.ACTIVITY,
                            category = BugReportCategory.USB,
                            feature = "UsbTransferCoordinator.send",
                            summary = "USB AOA send completed",
                            detail = "bytes=${result.bytesTransferred} total=${result.totalBytes} resumedFrom=${result.resumedFromOffset}"
                        )
                        _state.update {
                            it.copy(
                                isTransferring = false,
                                statusMessage = "Sent ${result.fileName}",
                                errorMessage = null
                            )
                        }
                    }

                    WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED -> {
                        throw IOException(
                            if (detection.isChargeOnlyCable) {
                                "Charge-only cable cannot transfer data"
                            } else {
                                "No wired USB data link detected"
                            }
                        )
                    }
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        isTransferring = false,
                        isListening = false,
                        statusMessage = "Transfer canceled"
                    )
                }
            } catch (t: Throwable) {
                BugReportRecorder.record(
                    level = BugReportLevel.ERROR,
                    category = BugReportCategory.USB,
                    feature = "UsbTransferCoordinator.send",
                    summary = "USB send failed: ${t.javaClass.simpleName}",
                    detail = t.message.orEmpty()
                )
                _state.update {
                    it.copy(
                        isTransferring = false,
                        isListening = false,
                        errorMessage = t.message ?: "USB transfer failed"
                    )
                }
            } finally {
                activeUsbLink = null
                tempFile?.let { runCatching { it.delete() } }
            }
        }
    }

    fun startReceive(
        fileName: String,
        expectedBytes: Long,
        ncmPort: Int = DEFAULT_NCM_PORT,
        linkSealFactory: (() -> LinkSeal)? = null
    ) {
        if (activeJob?.isActive == true) {
            _state.update { it.copy(errorMessage = "Transfer already active") }
            return
        }
        val safeName = fileName.trim().ifBlank { "usb_received_${System.currentTimeMillis()}.bin" }
        val totalBytes = expectedBytes.coerceAtLeast(1L)
        val sessionId = UUID.randomUUID().toString().take(8)

        activeJob = scope.launch {
            _state.update {
                it.copy(
                    isTransferring = true,
                    telemetry = null,
                    statusMessage = "Checking USB link...",
                    errorMessage = null
                )
            }
            try {
                val detection = roleAdapter.detectRole()
                when (detection.mode) {
                    WiredUsbRoleMode.USB_ETHERNET_NCM -> {
                        val port = ncmPort.coerceIn(1024, 65535)
                        val server = ServerSocket(port)
                        activeServerSocket = server
                        _state.update {
                            it.copy(
                                isListening = true,
                                listenPort = port,
                                statusMessage = "Listening on :$port for $safeName..."
                            )
                        }
                        val result = server.use { ss ->
                            engine.receiveFileParallelNcmTcp(
                                context = context,
                                serverSocket = ss,
                                sessionId = sessionId,
                                fileName = safeName,
                                totalBytes = totalBytes,
                                linkSealFactory = linkSealFactory,
                                scope = this,
                                onTelemetry = { snap ->
                                    _state.update { s -> s.copy(telemetry = snap) }
                                }
                            )
                        }
                        BugReportRecorder.record(
                            level = BugReportLevel.ACTIVITY,
                            category = BugReportCategory.USB,
                            feature = "UsbTransferCoordinator.receive",
                            summary = "USB NCM receive completed",
                            detail = "bytes=${result.bytesTransferred} total=${result.totalBytes} resumedFrom=${result.resumedFromOffset}"
                        )
                        _state.update {
                            it.copy(
                                isTransferring = false,
                                isListening = false,
                                statusMessage = "Saved ${result.fileName}",
                                errorMessage = null
                            )
                        }
                    }

                    WiredUsbRoleMode.USB_HOST_AOA,
                    WiredUsbRoleMode.USB_ACCESSORY_AOA -> {
                        val link = openOrAwaitAoaUsbLink(detection)
                        activeUsbLink = link
                        _state.update { it.copy(statusMessage = "Receiving $safeName over USB AOA...") }
                        val result = link.use { usb ->
                            engine.receiveFileOverUsbLink(
                                context = context,
                                link = usb,
                                sessionId = sessionId,
                                fileName = safeName,
                                totalBytes = totalBytes,
                                linkSeal = linkSealFactory?.invoke(),
                                scope = this,
                                onTelemetry = { snap ->
                                    _state.update { s -> s.copy(telemetry = snap) }
                                }
                            )
                        }
                        BugReportRecorder.record(
                            level = BugReportLevel.ACTIVITY,
                            category = BugReportCategory.USB,
                            feature = "UsbTransferCoordinator.receive",
                            summary = "USB AOA receive completed",
                            detail = "bytes=${result.bytesTransferred} total=${result.totalBytes} resumedFrom=${result.resumedFromOffset}"
                        )
                        _state.update {
                            it.copy(
                                isTransferring = false,
                                isListening = false,
                                statusMessage = "Saved ${result.fileName}",
                                errorMessage = null
                            )
                        }
                    }

                    WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED -> {
                        throw IOException(
                            if (detection.isChargeOnlyCable) {
                                "Charge-only cable cannot transfer data"
                            } else {
                                "No wired USB data link detected"
                            }
                        )
                    }
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        isTransferring = false,
                        isListening = false,
                        statusMessage = "Receive canceled"
                    )
                }
            } catch (t: Throwable) {
                BugReportRecorder.record(
                    level = BugReportLevel.ERROR,
                    category = BugReportCategory.USB,
                    feature = "UsbTransferCoordinator.receive",
                    summary = "USB receive failed: ${t.javaClass.simpleName}",
                    detail = t.message.orEmpty()
                )
                _state.update {
                    it.copy(
                        isTransferring = false,
                        isListening = false,
                        errorMessage = t.message ?: "USB receive failed"
                    )
                }
            } finally {
                runCatching { activeServerSocket?.close() }
                activeServerSocket = null
                activeUsbLink = null
            }
        }
    }

    fun cancelActive() {
        runCatching { activeServerSocket?.close() }
        activeServerSocket = null
        runCatching { activeUsbLink?.close() }
        activeUsbLink = null
        activeJob?.cancel()
        activeJob = null
        _state.update {
            it.copy(
                isTransferring = false,
                isListening = false,
                statusMessage = "Canceled"
            )
        }
    }

    fun clearMessages() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    private suspend fun openOrAwaitAoaUsbLink(initialDetection: WiredUsbDetectionResult): WiredUsbLink {
        when (initialDetection.mode) {
            WiredUsbRoleMode.USB_ACCESSORY_AOA -> {
                val accessory = initialDetection.accessory
                    ?: throw IOException("No USB Accessory attached")
                if (!ensureUsbAccessoryPermission(accessory)) {
                    throw IOException("USB Accessory permission denied by user")
                }
                return roleAdapter.openUsbLink()
                    ?: throw IOException("Unable to open USB Accessory link")
            }

            WiredUsbRoleMode.USB_HOST_AOA -> {
                val initialDevice = initialDetection.hostDevice
                    ?: throw IOException("No USB Host device attached")
                if (!ensureUsbHostPermission(initialDevice)) {
                    throw IOException("USB permission denied by user")
                }
                roleAdapter.openUsbLink()?.let { return it }

                // openUsbLink() returned null after sending AOA_START_ACCESSORY (53); await peer re-enumeration.
                _state.update {
                    it.copy(statusMessage = "Waiting for peer to reconnect in USB AOA mode...")
                }
                BugReportRecorder.record(
                    level = BugReportLevel.BACKGROUND,
                    category = BugReportCategory.USB,
                    feature = "UsbTransferCoordinator",
                    summary = "Negotiated AOA mode; awaiting peer USB re-enumeration"
                )
                val deadline = System.currentTimeMillis() + AOA_REENUMERATION_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    withTimeoutOrNull(AOA_POLL_INTERVAL_MS) {
                        usbAttachSignals.first()
                    }
                    val next = roleAdapter.detectRole()
                    when {
                        next.mode == WiredUsbRoleMode.USB_HOST_AOA &&
                            next.hostDevice != null &&
                            WiredUsbHostLink.isAoaDevice(next.hostDevice) -> {
                            if (!ensureUsbHostPermission(next.hostDevice)) {
                                throw IOException("USB AOA permission denied by user")
                            }
                            roleAdapter.openUsbLink()?.let { return it }
                        }

                        next.mode == WiredUsbRoleMode.USB_ACCESSORY_AOA && next.accessory != null -> {
                            if (!ensureUsbAccessoryPermission(next.accessory)) {
                                throw IOException("USB Accessory permission denied by user")
                            }
                            roleAdapter.openUsbLink()?.let { return it }
                        }
                    }
                }
                throw IOException("Timed out waiting for peer USB AOA reconnection")
            }

            else -> throw IOException("USB AOA mode not active")
        }
    }

    private suspend fun ensureUsbHostPermission(device: UsbDevice): Boolean {
        val mgr = usbManager ?: return true
        if (mgr.hasPermission(device)) return true
        _state.update { it.copy(statusMessage = "Approve USB access prompt to continue...") }
        val granted = requestUsbPermission(
            requestCall = { pi -> mgr.requestPermission(device, pi) },
            recheckGranted = { mgr.hasPermission(device) }
        )
        if (!granted) {
            BugReportRecorder.record(
                level = BugReportLevel.WARNING,
                category = BugReportCategory.USB,
                feature = "UsbTransferCoordinator",
                summary = "USB host permission not granted"
            )
        }
        return granted
    }

    private suspend fun ensureUsbAccessoryPermission(accessory: UsbAccessory): Boolean {
        val mgr = usbManager ?: return true
        if (mgr.hasPermission(accessory)) return true
        _state.update { it.copy(statusMessage = "Approve USB accessory prompt to continue...") }
        val granted = requestUsbPermission(
            requestCall = { pi -> mgr.requestPermission(accessory, pi) },
            recheckGranted = { mgr.hasPermission(accessory) }
        )
        if (!granted) {
            BugReportRecorder.record(
                level = BugReportLevel.WARNING,
                category = BugReportCategory.USB,
                feature = "UsbTransferCoordinator",
                summary = "USB accessory permission not granted"
            )
        }
        return granted
    }

    private suspend fun requestUsbPermission(
        requestCall: (PendingIntent) -> Unit,
        recheckGranted: () -> Boolean
    ): Boolean {
        if (recheckGranted()) return true
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                    recheckGranted()
                if (!deferred.isCompleted) {
                    deferred.complete(granted)
                }
            }
        }
        var registered = false
        return try {
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            val registerRes = runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
            }
            if (registerRes.isFailure) {
                return recheckGranted()
            }
            registered = true
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val piIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, USB_PERMISSION_REQ_CODE, piIntent, flags)
            requestCall(pi)
            withTimeoutOrNull(USB_PERMISSION_TIMEOUT_MS) { deferred.await() } ?: recheckGranted()
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            recheckGranted()
        } finally {
            if (registered) {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }
    }

    private fun cleanupStaleStageFiles() {
        runCatching {
            val dir = File(context.cacheDir, USB_STAGE_DIR)
            if (!dir.exists() || !dir.isDirectory) return
            dir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }

    private fun resolveLocalFile(uri: Uri): File? {
        if (uri.scheme == "file") {
            val f = uri.path?.let { File(it) }
            if (f != null && f.exists() && f.canRead()) return f
        }
        if (DocumentsContract.isDocumentUri(context, uri) &&
            uri.authority == "com.android.externalstorage.documents"
        ) {
            val docId = DocumentsContract.getDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2 && parts[0].equals("primary", ignoreCase = true)) {
                val candidate = File(Environment.getExternalStorageDirectory(), parts[1])
                if (candidate.exists() && candidate.canRead()) return candidate
            }
        }
        return null
    }

    private suspend fun stageUriToCache(uri: Uri, displayName: String): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, USB_STAGE_DIR).apply { mkdirs() }
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(dir, "${System.currentTimeMillis()}_$safeName")
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Unable to open selected file")
        val declaredSize = pfd.statSize
        if (declaredSize > 0L) {
            engine.verifyAvailableStorage(dir, declaredSize)
        }
        pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { input ->
                outFile.outputStream().use { output ->
                    val buf = ByteArray(Usb20GbTransferEngine.MIN_CHUNK_BYTES)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                }
            }
        }
        outFile
    }

    companion object {
        const val DEFAULT_NCM_PORT = 45460
        private const val ACTION_USB_PERMISSION = "com.omni.bridge.USB_PERMISSION"
        private const val USB_STAGE_DIR = "usb_stage"
        private const val CHARGE_ONLY_ERROR_MESSAGE = "Charge-only cable detected"
        private const val USB_PERMISSION_REQ_CODE = 45461
        private const val USB_PERMISSION_TIMEOUT_MS = 25_000L
        private const val AOA_REENUMERATION_TIMEOUT_MS = 8_000L
        private const val AOA_POLL_INTERVAL_MS = 350L
    }
}
