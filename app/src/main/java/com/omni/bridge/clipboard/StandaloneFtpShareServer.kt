package com.omni.bridge.clipboard

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.omni.bridge.security.DeviceTlsKeystore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

data class StandaloneFtpServerState(
    val isRunning: Boolean = false,
    val ftpUrl: String = "",
    val listenPort: Int = StandaloneFtpShareServer.DEFAULT_FTP_PORT,
    val activeClients: Int = 0,
    val sharedFilesCount: Int = 0,
    val sessionPin: String = "",
    val statusMessage: String = "FTP Server Standby"
)

/**
 * On-demand embedded RFC-959 / RFC-4217 Explicit FTPS server (`AUTH TLS` -> `PBSZ 0` -> `PROT P`)
 * on port 2121 (`ftps://<local-ip>:2121/`), plus connectionless Bluetooth OPP and native Android
 * App-to-App share launcher.
 */
class StandaloneFtpShareServer(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val localIpv4Provider: () -> String? = { null },
    private val hostedItemsProvider: () -> List<QuickShareHostedItem> = { emptyList() },
    private val sessionPinProvider: () -> String = { "" },
    var allowAuthenticatedUploads: Boolean = false,
    private val tlsContextProvider: (() -> SSLContext?)? = null
) {
    private val _state = MutableStateFlow(StandaloneFtpServerState())
    val state: StateFlow<StandaloneFtpServerState> = _state.asStateFlow()

    private var controlServerSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val connectedClientCount = AtomicInteger(0)
    private val secureRandom = SecureRandom()
    private val failedAuthByIp = ConcurrentHashMap<String, IpAuthRateState>()

    @Volatile
    private var activeEphemeralPin: String = ""

    @Volatile
    private var activeEphemeralToken128: String = ""

    private val fallbackTlsContext: SSLContext? by lazy {
        runCatching { DeviceTlsKeystore(context.applicationContext).buildMutualTlsContext() }.getOrNull()
    }

    private data class IpAuthRateState(
        var failedCount: Int = 0,
        var windowStartMs: Long = System.currentTimeMillis(),
        var lockedUntilMs: Long = 0L
    )

    private fun resolveSslContext(): SSLContext? =
        tlsContextProvider?.invoke() ?: fallbackTlsContext

    private fun generateEphemeralSixDigitPin(): String =
        "%06d".format(Locale.US, secureRandom.nextInt(1_000_000))

    private fun generateEphemeralToken128Hex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun resolveEffectivePin(): String {
        val provided = sessionPinProvider().trim()
        if (PIN_6_REGEX.matches(provided)) return provided
        return activeEphemeralPin.ifBlank {
            generateEphemeralSixDigitPin().also { activeEphemeralPin = it }
        }
    }

    private fun buildFtpDisplayUrl(ip: String, port: Int, pin: String): String {
        return "ftps://bridge:$pin@$ip:$port/"
    }

    fun startServer(port: Int = DEFAULT_FTP_PORT): Boolean {
        if (_state.value.isRunning && controlServerSocket?.isClosed == false) {
            refreshStateUrl()
            return true
        }
        stopServer()
        return runCatching {
            val server = ServerSocket(port).apply {
                reuseAddress = true
            }
            controlServerSocket = server
            val ip = resolveBestLocalIp()
            val sharedDir = resolveSharedRootDirectory()
            val count = countAvailableFiles(sharedDir)
            activeEphemeralPin = generateEphemeralSixDigitPin()
            activeEphemeralToken128 = generateEphemeralToken128Hex()
            val pin = resolveEffectivePin()
            val url = buildFtpDisplayUrl(ip, port, pin)
            _state.value = StandaloneFtpServerState(
                isRunning = true,
                ftpUrl = url,
                listenPort = port,
                activeClients = 0,
                sharedFilesCount = count,
                sessionPin = pin,
                statusMessage = "FTPS active on ftps://$ip:$port/ (AUTH TLS · User: bridge · PIN: $pin)"
            )
            acceptJob = scope.launch {
                while (isActive && !server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    launch { handleFtpClient(client, sharedDir) }
                }
            }
            true
        }.getOrElse { err ->
            _state.update {
                it.copy(
                    isRunning = false,
                    statusMessage = "FTPS bind failed: ${err.message ?: "port busy"}"
                )
            }
            false
        }
    }

    fun stopServer() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { controlServerSocket?.close() }
        controlServerSocket = null
        connectedClientCount.set(0)
        failedAuthByIp.clear()
        activeEphemeralPin = ""
        activeEphemeralToken128 = ""
        _state.value = StandaloneFtpServerState(
            isRunning = false,
            ftpUrl = "",
            statusMessage = "FTP Server Stopped"
        )
    }

    fun toggleServer(): Boolean {
        return if (_state.value.isRunning) {
            stopServer()
            false
        } else {
            startServer()
        }
    }

    fun refreshStateUrl() {
        if (!_state.value.isRunning) return
        val ip = resolveBestLocalIp()
        val port = _state.value.listenPort
        val count = countAvailableFiles(resolveSharedRootDirectory())
        val pin = resolveEffectivePin()
        val url = buildFtpDisplayUrl(ip, port, pin)
        _state.update {
            it.copy(
                ftpUrl = url,
                sharedFilesCount = count,
                sessionPin = pin,
                statusMessage = "FTPS active on ftps://$ip:$port/ ($count file(s) · PIN: $pin)"
            )
        }
    }

    private fun countAvailableFiles(rootDir: File): Int {
        val dirCount = rootDir.listFiles()?.count { it.isFile } ?: 0
        val hostedCount = hostedItemsProvider().size
        return dirCount + hostedCount
    }

    private fun resolveBestLocalIp(): String {
        val provided = localIpv4Provider()?.trim()
        if (!provided.isNullOrBlank() && provided != "0.0.0.0" && provided != "127.0.0.1") {
            return provided
        }
        return runCatching {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val host = addr.hostAddress ?: continue
                    if (!addr.isLoopbackAddress && host.indexOf(':') < 0) {
                        return@runCatching host
                    }
                }
            }
            "192.168.43.1"
        }.getOrDefault("192.168.43.1")
    }

    private fun resolveSharedRootDirectory(): File {
        val pubDownloads = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Bridge"
        )
        return if (pubDownloads.exists() || pubDownloads.mkdirs()) {
            pubDownloads
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "Bridge").apply {
                mkdirs()
            }
        }
    }

    private fun checkLockoutRemainingSec(ip: String): Long {
        val st = failedAuthByIp[ip] ?: return 0L
        val now = System.currentTimeMillis()
        synchronized(st) {
            if (st.lockedUntilMs > now) {
                return ((st.lockedUntilMs - now) / 1000L).coerceAtLeast(1L)
            }
            if (now - st.windowStartMs > AUTH_WINDOW_MS) {
                st.failedCount = 0
                st.windowStartMs = now
                st.lockedUntilMs = 0L
            }
            return 0L
        }
    }

    private fun recordFailedAuth(ip: String): Long {
        val now = System.currentTimeMillis()
        val st = failedAuthByIp.computeIfAbsent(ip) { IpAuthRateState(0, now, 0L) }
        synchronized(st) {
            if (now - st.windowStartMs > AUTH_WINDOW_MS) {
                st.failedCount = 0
                st.windowStartMs = now
            }
            st.failedCount++
            if (st.failedCount >= MAX_AUTH_FAILURES) {
                st.lockedUntilMs = now + AUTH_LOCKOUT_MS
                return (AUTH_LOCKOUT_MS / 1000L)
            }
            return 0L
        }
    }

    private fun resolveSafeFtpFile(rootDir: File, rawArg: String): File? {
        val clean = rawArg.trim().trimStart('/', '\\')
        if (clean.isEmpty()) return null
        val segments = clean.split('/', '\\')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }
        val rootCanon = rootDir.canonicalFile
        val candidate = File(rootCanon, segments.joinToString(File.separator)).canonicalFile
        if (!candidate.path.startsWith(rootCanon.path + File.separator)) {
            return null
        }
        return candidate
    }

    private fun acceptTlsDataSocket(
        pasv: ServerSocket,
        controlSocket: Socket,
        sslContext: SSLContext
    ): SSLSocket? {
        val raw = pasv.accept()
        val expectedIp = controlSocket.inetAddress?.hostAddress
        val dataIp = raw.inetAddress?.hostAddress
        if (expectedIp.isNullOrBlank() || dataIp != expectedIp) {
            runCatching { raw.close() }
            return null
        }
        return runCatching {
            (sslContext.socketFactory.createSocket(
                raw,
                dataIp,
                raw.port,
                true
            ) as SSLSocket).apply {
                useClientMode = false
                soTimeout = 20_000
                startHandshake()
            }
        }.onFailure {
            runCatching { raw.close() }
        }.getOrNull()
    }

    private fun handleFtpClient(initialSocket: Socket, rootDir: File) {
        val activeNow = connectedClientCount.incrementAndGet()
        _state.update { it.copy(activeClients = activeNow) }
        var socket: Socket = initialSocket
        var passiveServer: ServerSocket? = null

        try {
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
            if (!com.omni.bridge.network.InternetShareProxyServer.isAuthorizedPeerSubnetIp(remoteIp)) {
                return
            }
            socket.soTimeout = 120_000
            var reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            var writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)

            fun reply(code: Int, text: String) {
                writer.print("$code $text\r\n")
                writer.flush()
            }

            val expectedPin = resolveEffectivePin()
            val expectedToken128 = activeEphemeralToken128
            var isAuthenticated = false
            var tlsUpgraded = false
            var pbszSet = false
            var protPrivate = false
            var pendingUsername = ""

            reply(220, "Bridge Explicit FTPS Server Ready (AUTH TLS required)")
            var currentDir = rootDir

            while (!socket.isClosed) {
                val rawLine = reader.readLine() ?: break
                val parts = rawLine.trim().split(" ", limit = 2)
                val cmd = parts.firstOrNull()?.uppercase(Locale.US).orEmpty()
                val arg = parts.getOrNull(1)?.trim().orEmpty()

                if (!tlsUpgraded && cmd !in setOf("AUTH", "FEAT", "SYST", "OPTS", "NOOP", "QUIT")) {
                    reply(534, "Policy requires TLS (send AUTH TLS first)")
                    continue
                }

                if (!isAuthenticated && cmd !in setOf("AUTH", "PBSZ", "PROT", "USER", "PASS", "SYST", "FEAT", "OPTS", "QUIT", "NOOP")) {
                    reply(530, "Please log in with USER bridge and PASS <6-digit-PIN>")
                    continue
                }

                when (cmd) {
                    "AUTH" -> {
                        if (!arg.equals("TLS", ignoreCase = true) && !arg.equals("SSL", ignoreCase = true)) {
                            reply(504, "Unsupported AUTH mechanism; use AUTH TLS")
                        } else if (tlsUpgraded) {
                            reply(503, "TLS already active")
                        } else {
                            val sslCtx = resolveSslContext()
                            if (sslCtx == null) {
                                reply(431, "TLS service unavailable")
                            } else {
                                reply(234, "AUTH TLS OK")
                                val tlsSock = (sslCtx.socketFactory.createSocket(
                                    socket,
                                    socket.inetAddress?.hostAddress ?: "localhost",
                                    socket.port,
                                    true
                                ) as SSLSocket).apply {
                                    useClientMode = false
                                    soTimeout = 120_000
                                    startHandshake()
                                }
                                socket = tlsSock
                                reader = BufferedReader(InputStreamReader(tlsSock.getInputStream(), Charsets.UTF_8))
                                writer = PrintWriter(OutputStreamWriter(tlsSock.getOutputStream(), Charsets.UTF_8), true)
                                tlsUpgraded = true
                            }
                        }
                    }
                    "PBSZ" -> {
                        if (!tlsUpgraded) {
                            reply(503, "Send AUTH TLS first")
                        } else if (arg == "0") {
                            pbszSet = true
                            reply(200, "PBSZ=0")
                        } else {
                            reply(501, "Only PBSZ 0 is supported")
                        }
                    }
                    "PROT" -> {
                        if (!tlsUpgraded || !pbszSet) {
                            reply(503, "Send AUTH TLS and PBSZ 0 first")
                        } else if (arg.equals("P", ignoreCase = true)) {
                            protPrivate = true
                            reply(200, "Protection level set to Private")
                        } else {
                            reply(534, "Protection level '$arg' denied; only PROT P is permitted")
                        }
                    }
                    "USER" -> {
                        val lockedSec = checkLockoutRemainingSec(remoteIp)
                        if (lockedSec > 0L) {
                            reply(530, "Too many failed attempts. Retry in ${lockedSec}s")
                            break
                        }
                        if (arg.equals("anonymous", ignoreCase = true) || arg.isBlank()) {
                            reply(530, "Anonymous login disabled; use USER bridge")
                        } else {
                            pendingUsername = arg
                            reply(331, "User name okay, enter 6-digit PIN or 128-bit token as password")
                        }
                    }
                    "PASS" -> {
                        val lockedSec = checkLockoutRemainingSec(remoteIp)
                        if (lockedSec > 0L) {
                            reply(530, "Too many failed attempts. Retry in ${lockedSec}s")
                            break
                        }
                        val cleanArg = arg.replace("-", "").trim()
                        val pinMatch = expectedPin.isNotBlank() && MessageDigest.isEqual(
                            cleanArg.toByteArray(Charsets.UTF_8),
                            expectedPin.toByteArray(Charsets.UTF_8)
                        )
                        val tokenMatch = expectedToken128.isNotBlank() && MessageDigest.isEqual(
                            arg.trim().toByteArray(Charsets.UTF_8),
                            expectedToken128.toByteArray(Charsets.UTF_8)
                        )
                        if (pendingUsername.isNotBlank() && (pinMatch || tokenMatch)) {
                            failedAuthByIp.remove(remoteIp)
                            isAuthenticated = true
                            reply(230, "FTPS login successful")
                        } else {
                            val lockedNow = recordFailedAuth(remoteIp)
                            if (lockedNow > 0L) {
                                reply(530, "Too many failed attempts. Locked for ${lockedNow}s")
                                break
                            } else {
                                reply(530, "Invalid Quick Share PIN or token")
                            }
                        }
                    }
                    "SYST" -> reply(215, "UNIX Type: L8")
                    "FEAT" -> {
                        writer.print("211-Features:\r\n AUTH TLS\r\n PBSZ\r\n PROT\r\n UTF8\r\n EPSV\r\n PASV\r\n SIZE\r\n211 End\r\n")
                        writer.flush()
                    }
                    "OPTS" -> reply(200, "UTF8 mode enabled")
                    "PWD", "XPWD" -> reply(257, "\"/\" is current directory")
                    "TYPE" -> reply(200, "Type set to $arg")
                    "CWD", "XCWD" -> {
                        currentDir = rootDir
                        reply(250, "Directory changed to /")
                    }
                    "CDUP", "XCUP" -> {
                        currentDir = rootDir
                        reply(250, "Directory changed to /")
                    }
                    "NOOP" -> reply(200, "OK")
                    "PASV" -> {
                        if (!tlsUpgraded || !protPrivate) {
                            reply(534, "Data channel protection required (AUTH TLS -> PBSZ 0 -> PROT P)")
                            continue
                        }
                        runCatching { passiveServer?.close() }
                        val pasv = ServerSocket(0)
                        passiveServer = pasv
                        val localAddr = socket.localAddress?.hostAddress
                            ?.takeIf { it.isNotBlank() && !it.contains(':') && it != "0.0.0.0" }
                            ?: resolveBestLocalIp()
                        val ipParts = localAddr.split('.').mapNotNull { it.toIntOrNull() }
                        val p1 = (pasv.localPort shr 8) and 0xFF
                        val p2 = pasv.localPort and 0xFF
                        if (ipParts.size == 4) {
                            reply(227, "Entering Passive Mode (${ipParts[0]},${ipParts[1]},${ipParts[2]},${ipParts[3]},$p1,$p2)")
                        } else {
                            reply(227, "Entering Passive Mode (127,0,0,1,$p1,$p2)")
                        }
                    }
                    "EPSV" -> {
                        if (!tlsUpgraded || !protPrivate) {
                            reply(534, "Data channel protection required (AUTH TLS -> PBSZ 0 -> PROT P)")
                            continue
                        }
                        runCatching { passiveServer?.close() }
                        val pasv = ServerSocket(0)
                        passiveServer = pasv
                        reply(229, "Entering Extended Passive Mode (|||${pasv.localPort}|)")
                    }
                    "LIST", "NLST" -> {
                        val pasv = passiveServer
                        val sslCtx = resolveSslContext()
                        if (!tlsUpgraded || !protPrivate) {
                            reply(534, "Data channel protection required (AUTH TLS -> PBSZ 0 -> PROT P)")
                        } else if (pasv == null || sslCtx == null) {
                            reply(425, "Use PASV or EPSV first")
                        } else {
                            reply(150, "Opening TLS data connection for directory list")
                            pasv.soTimeout = 15_000
                            val dataSocket = runCatching { acceptTlsDataSocket(pasv, socket, sslCtx) }.getOrNull()
                            if (dataSocket == null) {
                                runCatching { pasv.close() }
                                passiveServer = null
                                reply(425, "Data connection failed or control IP mismatch")
                            } else {
                                runCatching {
                                    dataSocket.use { ds ->
                                        val dataOut = PrintWriter(OutputStreamWriter(ds.getOutputStream(), Charsets.UTF_8), true)
                                        val dateFmt = SimpleDateFormat("MMM dd HH:mm", Locale.US)
                                        val hosted = hostedItemsProvider()
                                        hosted.forEach { item ->
                                            val size = item.sizeBytes.coerceAtLeast(1024L)
                                            val dateStr = dateFmt.format(Date(item.createdAtMs))
                                            if (cmd == "NLST") {
                                                dataOut.print("${item.fileName}\r\n")
                                            } else {
                                                dataOut.print("-rw-r--r-- 1 bridge bridge $size $dateStr ${item.fileName}\r\n")
                                            }
                                        }
                                        val hostedNames = hosted.map { it.fileName }.toSet()
                                        currentDir.listFiles()?.filter { it.isFile && !hostedNames.contains(it.name) }?.forEach { file ->
                                            val dateStr = dateFmt.format(Date(file.lastModified()))
                                            if (cmd == "NLST") {
                                                dataOut.print("${file.name}\r\n")
                                            } else {
                                                dataOut.print("-rw-r--r-- 1 bridge bridge ${file.length()} $dateStr ${file.name}\r\n")
                                            }
                                        }
                                        dataOut.flush()
                                    }
                                }
                                runCatching { pasv.close() }
                                passiveServer = null
                                reply(226, "Transfer complete")
                            }
                        }
                    }
                    "SIZE" -> {
                        val safeFile = resolveSafeFtpFile(currentDir, arg)
                        val cleanName = arg.trim().trimStart('/')
                        val hosted = if (safeFile != null) {
                            hostedItemsProvider().firstOrNull { it.fileName.equals(cleanName, ignoreCase = true) }
                        } else null
                        when {
                            hosted != null -> reply(213, hosted.sizeBytes.coerceAtLeast(0L).toString())
                            safeFile != null && safeFile.exists() && safeFile.isFile -> reply(213, safeFile.length().toString())
                            else -> reply(550, "File not found or access denied")
                        }
                    }
                    "RETR" -> {
                        val pasv = passiveServer
                        val sslCtx = resolveSslContext()
                        val safeFile = resolveSafeFtpFile(currentDir, arg)
                        val cleanName = arg.trim().trimStart('/')
                        val hosted = if (safeFile != null) {
                            hostedItemsProvider().firstOrNull { it.fileName.equals(cleanName, ignoreCase = true) }
                        } else null
                        if (!tlsUpgraded || !protPrivate) {
                            reply(534, "Data channel protection required (AUTH TLS -> PBSZ 0 -> PROT P)")
                        } else if (pasv == null || sslCtx == null) {
                            reply(425, "Use PASV or EPSV first")
                        } else if (hosted == null && (safeFile == null || !safeFile.exists() || !safeFile.isFile)) {
                            runCatching { pasv.close() }
                            passiveServer = null
                            reply(550, "File not found or access denied")
                        } else {
                            reply(150, "Opening TLS binary data connection for $cleanName")
                            pasv.soTimeout = 20_000
                            val dataSocket = runCatching { acceptTlsDataSocket(pasv, socket, sslCtx) }.getOrNull()
                            if (dataSocket == null) {
                                runCatching { pasv.close() }
                                passiveServer = null
                                reply(425, "Data connection failed or control IP mismatch")
                            } else {
                                runCatching {
                                    dataSocket.use { ds ->
                                        val out = ds.getOutputStream()
                                        if (hosted != null) {
                                            context.contentResolver.openInputStream(hosted.uri)?.use { input ->
                                                input.copyTo(out, 32 * 1024)
                                            }
                                        } else if (safeFile != null) {
                                            FileInputStream(safeFile).use { input ->
                                                input.copyTo(out, 32 * 1024)
                                            }
                                        }
                                        out.flush()
                                    }
                                }
                                runCatching { pasv.close() }
                                passiveServer = null
                                _state.update { it.copy(statusMessage = "FTPS sent $cleanName") }
                                reply(226, "Transfer complete")
                            }
                        }
                    }
                    "STOR" -> {
                        val pasv = passiveServer
                        val sslCtx = resolveSslContext()
                        if (!tlsUpgraded || !protPrivate) {
                            reply(534, "Data channel protection required (AUTH TLS -> PBSZ 0 -> PROT P)")
                        } else if (!allowAuthenticatedUploads) {
                            runCatching { pasv?.close() }
                            passiveServer = null
                            reply(550, "Uploads disabled in read-only FTPS mode")
                        } else {
                            val safeName = arg.substringAfterLast('/').substringAfterLast('\\')
                                .replace(Regex("""[^a-zA-Z0-9._\- ]"""), "_")
                                .trimStart('.')
                                .ifBlank { "ftp_upload_${System.currentTimeMillis()}.bin" }
                            val targetFile = resolveSafeFtpFile(currentDir, safeName)
                            if (pasv == null || sslCtx == null) {
                                reply(425, "Use PASV or EPSV first")
                            } else if (targetFile == null) {
                                runCatching { pasv.close() }
                                passiveServer = null
                                reply(550, "Invalid upload path")
                            } else {
                                reply(150, "Ready to receive $safeName over TLS")
                                pasv.soTimeout = 20_000
                                val dataSocket = runCatching { acceptTlsDataSocket(pasv, socket, sslCtx) }.getOrNull()
                                if (dataSocket == null) {
                                    runCatching { pasv.close() }
                                    passiveServer = null
                                    reply(425, "Data connection failed or control IP mismatch")
                                } else {
                                    runCatching {
                                        dataSocket.use { ds ->
                                            FileOutputStream(targetFile).use { fileOut ->
                                                val input = ds.getInputStream()
                                                val buf = ByteArray(32 * 1024)
                                                var totalBytes = 0L
                                                while (true) {
                                                    val read = input.read(buf)
                                                    if (read <= 0) break
                                                    totalBytes += read
                                                    if (totalBytes > MAX_FTP_UPLOAD_BYTES) {
                                                        throw SecurityException("FTPS upload exceeded max allowed size")
                                                    }
                                                    fileOut.write(buf, 0, read)
                                                }
                                                fileOut.flush()
                                            }
                                        }
                                    }
                                    runCatching { pasv.close() }
                                    passiveServer = null
                                    refreshStateUrl()
                                    _state.update { it.copy(statusMessage = "FTPS received $safeName into Downloads/Bridge") }
                                    reply(226, "Upload complete")
                                }
                            }
                        }
                    }
                    "QUIT" -> {
                        reply(221, "Goodbye")
                        break
                    }
                    else -> reply(502, "Command not implemented")
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { passiveServer?.close() }
            runCatching { socket.close() }
            val remaining = connectedClientCount.decrementAndGet().coerceAtLeast(0)
            _state.update { it.copy(activeClients = remaining) }
        }
    }

    companion object {
        const val DEFAULT_FTP_PORT = 2121
        const val MAX_FTP_UPLOAD_BYTES = 512L * 1024L * 1024L
        private val PIN_6_REGEX = Regex("^\\d{6}$")
        private const val MAX_AUTH_FAILURES = 5
        private const val AUTH_WINDOW_MS = 120_000L
        private const val AUTH_LOCKOUT_MS = 60_000L

        /**
         * Launches connectionless Bluetooth OPP file transfer (`com.android.bluetooth`) for one or
         * more URIs without requiring prior Bridge pairing. Falls back gracefully to the system
         * share sheet if the OEM Bluetooth package uses a custom package name.
         */
        fun launchDirectBluetoothFileShare(context: Context, uris: List<Uri>): Boolean {
            if (uris.isEmpty()) return false
            return runCatching {
                val baseIntent = if (uris.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = context.contentResolver.getType(uris.first()) ?: "*/*"
                        putExtra(Intent.EXTRA_STREAM, uris.first())
                        clipData = ClipData.newRawUri("Bridge BT Share", uris.first())
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                    }
                }.apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }

                val btIntent = Intent(baseIntent).apply {
                    setPackage("com.android.bluetooth")
                }
                val pm = context.packageManager
                if (btIntent.resolveActivity(pm) != null) {
                    context.startActivity(btIntent)
                } else {
                    val chooser = Intent.createChooser(baseIntent, "Share via Bluetooth or Nearby").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(chooser)
                }
                true
            }.getOrDefault(false)
        }

        /**
         * Launches native Android App-to-App system share sheet for files or text without requiring
         * any connected Bridge device.
         */
        fun launchSystemAppToAppShare(
            context: Context,
            uris: List<Uri> = emptyList(),
            text: String? = null
        ): Boolean {
            return runCatching {
                val shareIntent = when {
                    uris.size == 1 -> Intent(Intent.ACTION_SEND).apply {
                        type = context.contentResolver.getType(uris.first()) ?: "*/*"
                        putExtra(Intent.EXTRA_STREAM, uris.first())
                        if (!text.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    uris.size > 1 -> Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                        if (!text.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    !text.isNullOrBlank() -> Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    else -> return false
                }
                val chooser = Intent.createChooser(shareIntent, "Share with App").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                true
            }.getOrDefault(false)
        }
    }
}
