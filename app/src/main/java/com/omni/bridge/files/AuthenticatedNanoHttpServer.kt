package com.omni.bridge.files

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.util.Log
import com.omni.bridge.PacketCodec
import com.omni.bridge.RemoteDirectoryListing
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.UploadResultResponse
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext

/**
 * NanoHTTPD with Peer IP + Session Token auth, Byte-Range Upload Resume (`X-Resume-Offset`),
 * Pre-Write Disk Space Guard (`StatFs` + 10 MB safety margin so a full disk never crashes the app),
 * and Optional Receiver Approval staging.
 */
class AuthenticatedNanoHttpServer(
    private val appContext: Context,
    hostname: String?,
    port: Int,
    private val rootProvider: () -> File,
    private val sessionTokenProvider: () -> String? = { null },
    private val authorizedPeerIpsProvider: () -> Set<String> = { emptySet() },
    private val thumbnailEngine: WebpThumbnailEngine = WebpThumbnailEngine(),
    private val requireUserApprovalProvider: () -> Boolean = { false },
    private val quickShareResolver: (String) -> com.omni.bridge.clipboard.QuickShareHostedItem? = { null },
    private val quickDropAuthValidator: (String?) -> Boolean = { false },
    private val stagedQuickShareItemsProvider: () -> List<com.omni.bridge.clipboard.QuickShareHostedItem> = { emptyList() },
    private val onIncomingFileSaved: (fileName: String, mimeType: String, totalBytes: Long, savedFile: File, pendingApproval: Boolean) -> Unit = { _, _, _, _, _ -> },
    private val onInsufficientStorageError: (fileName: String, requiredBytes: Long, availableBytes: Long) -> Unit = { _, _, _ -> },
    private val expectedPeerIdProvider: (IHTTPSession) -> String? = { session ->
        session.headers["x-bridge-peer-id"]?.trim()?.takeIf { it.isNotBlank() }
    },
    private val tlsContextProvider: (() -> SSLContext?)? = null,
    private val onAutoStopped: () -> Unit = {},
    private val tempStreamGrantValidator: (String?) -> Boolean = { false },
    private val peerIdByIpProvider: (String) -> String? = { null },
    private val isFilesAllowedForPeer: (String) -> Boolean = { true }
) : NanoHTTPD(hostname, port) {

    private val mediaStoreEngine = OmniMediaStoreIndexEngine(appContext)
    private val activeTransfers = AtomicInteger(0)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val failedDropAuthByIp = ConcurrentHashMap<String, DropAuthRateState>()
    private val secureRandom = SecureRandom()

    @Volatile
    var basicCompatibilityModeEnabled: Boolean = false

    @Volatile
    var isTlsActive: Boolean = false
        private set

    private var idleWatchdogExecutor: ScheduledExecutorService? = null

    private data class DropAuthRateState(
        var failedCount: Int = 0,
        var windowStartMs: Long = System.currentTimeMillis(),
        var lockedUntilMs: Long = 0L
    )

    fun enableTls(sslContext: SSLContext) {
        makeSecure(sslContext.serverSocketFactory, null)
        isTlsActive = true
    }

    override fun start(timeout: Int, daemon: Boolean) {
        val sslCtx = tlsContextProvider?.invoke()
        if (sslCtx != null) {
            makeSecure(sslCtx.serverSocketFactory, null)
            isTlsActive = true
        } else {
            isTlsActive = false
        }
        lastActivityMs.set(System.currentTimeMillis())
        super.start(timeout, daemon)
        startIdleWatchdog()
    }

    override fun stop() {
        idleWatchdogExecutor?.shutdownNow()
        idleWatchdogExecutor = null
        failedDropAuthByIp.clear()
        isTlsActive = false
        super.stop()
    }

    private fun startIdleWatchdog() {
        idleWatchdogExecutor?.shutdownNow()
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AuthNanoHttp-IdleWatchdog").apply { isDaemon = true }
        }
        idleWatchdogExecutor = exec
        exec.scheduleAtFixedRate({
            val idleMs = System.currentTimeMillis() - lastActivityMs.get()
            if (activeTransfers.get() == 0 && idleMs >= IDLE_AUTO_STOP_MS) {
                Log.i("AuthNanoHttpServer", "Auto-stopping HTTP server after 5 min idle with 0 active transfers")
                runCatching { stop() }
                runCatching { onAutoStopped() }
            }
        }, 30L, 30L, TimeUnit.SECONDS)
    }

    private fun isValidPinFormat(candidate: String?): Boolean =
        !candidate.isNullOrBlank() && PIN_REGEX.matches(candidate.trim())

    private fun extractQuickDropKeyOrPin(session: IHTTPSession): String? {
        val headerKey = session.headers["x-quickdrop-key"]?.trim()
        if (isValidPinFormat(headerKey)) return headerKey
        val queryKey = session.parameters?.get("key")?.firstOrNull()?.trim()
            ?: session.parameters?.get("pin")?.firstOrNull()?.trim()
        if (isValidPinFormat(queryKey)) return queryKey
        val cookieHeader = session.headers["cookie"].orEmpty()
        for (part in cookieHeader.split(';')) {
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].trim() == "sb_drop_key") {
                val cookieVal = kv[1].trim()
                if (isValidPinFormat(cookieVal)) return cookieVal
            }
        }
        return null
    }

    private fun buildDropCookieHeader(token: String): String =
        buildDropCookieHeader(token = token, isTlsActive = isTlsActive)

    private fun isQuickDropAuthorized(session: IHTTPSession): Boolean {
        val remoteIp = session.remoteIpAddress?.trim().orEmpty().ifBlank { "unknown" }
        if (checkDropLockoutRemainingSec(remoteIp) > 0L) return false
        val candidate = extractQuickDropKeyOrPin(session) ?: return false
        val valid = quickDropAuthValidator(candidate)
        if (!valid) {
            recordFailedDropAuth(remoteIp)
        } else {
            failedDropAuthByIp.remove(remoteIp)
        }
        return valid
    }

    private fun isTempStreamAuthorized(session: IHTTPSession): Boolean {
        val candidate = session.headers["x-temp-auth"]?.trim()
            ?: session.parameters?.get("tempAuth")?.firstOrNull()?.trim()
        return tempStreamGrantValidator(candidate)
    }

    override fun serve(session: IHTTPSession): Response = try {
        lastActivityMs.set(System.currentTimeMillis())
        val uri = session.uri ?: "/"
        val qp: (String) -> String? = { key -> session.parameters?.get(key)?.firstOrNull() }
        if (session.method == Method.POST && uri == "/drop/auth") {
            handleWebDropAuth(session)
        } else if (session.method == Method.GET && (uri == "/" || uri == "/drop")) {
            handleWebDropPortalPage(session, qp("compat") == "1")
        } else if (session.method == Method.GET && uri == "/drop/download") {
            if (!isQuickDropAuthorized(session)) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Quick Drop PIN or QR key required")
            } else {
                trackTransfer { handleWebDropDownload(qp("name")) }
            }
        } else if (session.method == Method.POST && uri == "/drop/upload") {
            if (!isQuickDropAuthorized(session)) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Quick Drop PIN or QR key required")
            } else {
                trackTransfer { handleUpload(session, rawTargetDir = null, queryFilename = qp("filename"), isUntrustedQuickDrop = true) }
            }
        } else if (session.method == Method.POST && uri == "/dropbox/upload") {
            if (!isQuickDropAuthorized(session) && !isAuthorized(session)) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Drop-Box key or session token required")
            } else {
                trackTransfer { handleDropboxUpload(session, qp("sessionId"), qp("filename")) }
            }
        } else if (session.method == Method.GET && uri.startsWith("/quick/")) {
            if (!isQuickDropAuthorized(session) && !isAuthorized(session)) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Unauthorized")
            } else {
                val token = uri.removePrefix("/quick/").trim('/')
                trackTransfer { handleQuickShareDownload(token) }
            }
        } else if (session.method == Method.GET && uri == "/api/resource") {
            if (!isAuthorized(session)) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Unauthorized")
            } else if (!isFilesAccessAllowedForSession(session)) {
                filesAccessDeniedResponse()
            } else {
                val sealedId = qp("id")
                trackTransfer { handleSealedResource(session, sealedId) }
            }
        } else if (session.method == Method.GET && uri == "/api/proxy-uri") {
            val tempOk = isTempStreamAuthorized(session)
            val authOk = isAuthorized(session)
            if (!authOk && !tempOk) {
                newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Unauthorized")
            } else if (!tempOk && !isFilesAccessAllowedForSession(session)) {
                filesAccessDeniedResponse()
            } else {
                trackTransfer { handleSealedProxyUriRequest(session, qp("id")) }
            }
        } else if (!isAuthorized(session)) {
            newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "403 Forbidden: Unauthorized")
        } else if (!isFilesAccessAllowedForSession(session)) {
            filesAccessDeniedResponse()
        } else {
            when {
                session.method == Method.GET && uri == "/api/list" -> handleList(qp("path"), qp("bucket"))
                session.method == Method.GET && uri == "/api/download" -> trackTransfer { handleDownload(qp("path")) }
                session.method == Method.POST && uri == "/api/upload" -> trackTransfer { handleUpload(session, qp("path"), qp("filename")) }
                session.method == Method.GET && uri == "/api/stream" -> trackTransfer { handleStream(session, qp("path")) }
                session.method == Method.GET && uri == "/api/thumbnail" -> handleThumbnail(qp("path"))
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Unknown: ${session.method} $uri")
            }
        }
    } catch (sec: SecurityException) {
        newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, sec.message ?: "Forbidden path")
    } catch (e: Exception) {
        Log.w("AuthNanoHttpServer", "HTTP handler error: ${e.message}")
        newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Internal error")
    }

    private inline fun trackTransfer(block: () -> Response): Response {
        activeTransfers.incrementAndGet()
        return try {
            block()
        } finally {
            activeTransfers.decrementAndGet()
            lastActivityMs.set(System.currentTimeMillis())
        }
    }

    private fun escapeHtml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun sanitizeHeaderFilename(raw: String): String =
        sanitizeFilename(raw).replace("\"", "_").replace("\r", "").replace("\n", "")

    private fun generateCspNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    private fun Response.withWebDropSecurityHeaders(cspNonce: String? = null): Response {
        val scriptDirective = if (cspNonce != null) "'nonce-$cspNonce'" else "'self'"
        addHeader(
            "Content-Security-Policy",
            "default-src 'self'; script-src $scriptDirective; style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'"
        )
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("X-Frame-Options", "DENY")
        return this
    }

    private fun checkDropLockoutRemainingSec(ip: String): Long {
        val st = failedDropAuthByIp[ip] ?: return 0L
        val now = System.currentTimeMillis()
        synchronized(st) {
            if (st.lockedUntilMs > now) {
                return ((st.lockedUntilMs - now) / 1000L).coerceAtLeast(1L)
            }
            if (now - st.windowStartMs > DROP_AUTH_WINDOW_MS) {
                st.failedCount = 0
                st.windowStartMs = now
                st.lockedUntilMs = 0L
            }
            return 0L
        }
    }

    private fun recordFailedDropAuth(ip: String): Long {
        val now = System.currentTimeMillis()
        val st = failedDropAuthByIp.computeIfAbsent(ip) { DropAuthRateState(0, now, 0L) }
        synchronized(st) {
            if (now - st.windowStartMs > DROP_AUTH_WINDOW_MS) {
                st.failedCount = 0
                st.windowStartMs = now
            }
            st.failedCount++
            if (st.failedCount >= MAX_DROP_AUTH_FAILURES) {
                st.lockedUntilMs = now + DROP_AUTH_LOCKOUT_MS
                return (DROP_AUTH_LOCKOUT_MS / 1000L)
            }
            return 0L
        }
    }

    private fun handleWebDropAuth(session: IHTTPSession): Response {
        val remoteIp = session.remoteIpAddress?.trim().orEmpty().ifBlank { "unknown" }
        val lockedSec = checkDropLockoutRemainingSec(remoteIp)
        if (lockedSec > 0L) {
            return newFixedLengthResponse(
                Response.Status.TOO_MANY_REQUESTS,
                "application/json",
                """{"ok":false,"error":"Too many failed attempts. Retry in ${lockedSec}s"}"""
            ).withWebDropSecurityHeaders()
        }

        val bodyFiles = HashMap<String, String>()
        runCatching { session.parseBody(bodyFiles) }
        val rawPost = bodyFiles["postData"].orEmpty()
        val jsonCandidate = if (rawPost.trimStart().startsWith("{")) {
            runCatching {
                val obj = JSONObject(rawPost)
                obj.optString("pin", "").ifBlank { obj.optString("key", "") }
            }.getOrNull()
        } else null
        val candidate = (
            jsonCandidate
                ?: session.parameters?.get("pin")?.firstOrNull()
                ?: session.parameters?.get("key")?.firstOrNull()
                ?: session.headers["x-quickdrop-key"]
            )?.trim().orEmpty()

        if (!isValidPinFormat(candidate) || !quickDropAuthValidator(candidate)) {
            val lockedNow = recordFailedDropAuth(remoteIp)
            val status = if (lockedNow > 0L) Response.Status.TOO_MANY_REQUESTS else Response.Status.FORBIDDEN
            val msg = if (lockedNow > 0L) "Too many failed attempts. Locked for ${lockedNow}s" else "Invalid Quick Drop PIN"
            return newFixedLengthResponse(
                status,
                "application/json",
                """{"ok":false,"error":"$msg"}"""
            ).withWebDropSecurityHeaders()
        }

        failedDropAuthByIp.remove(remoteIp)
        return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""").apply {
            addHeader("Set-Cookie", buildDropCookieHeader(candidate))
            withWebDropSecurityHeaders()
        }
    }

    /**
     * Connectionless HTML5 Web Drop Portal (/drop).
     * Allows any nearby device on Wi-Fi or Hotspot to send or download files via browser without
     * installing Bridge or pairing devices first, protected by ephemeral QR key or 6-digit PIN
     * (via POST /drop/auth + HttpOnly cookie), CSP, and end-to-end WebCrypto SHA-256 verification.
     */
    private fun handleWebDropPortalPage(session: IHTTPSession, requestCompatMode: Boolean = false): Response {
        val cspNonce = generateCspNonce()
        if (!isQuickDropAuthorized(session)) {
            val lockHtml = """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width,initial-scale=1"/>
                  <title>Bridge Quick Drop — Enter PIN</title>
                  <style>
                    body { font-family: system-ui, -apple-system, Roboto, sans-serif; background:#0F141C; color:#E5E9F0; margin:0; padding:24px; display:flex; align-items:center; justify-content:center; min-height:85vh; }
                    .card { max-width:420px; width:100%; background:#18202C; border-radius:24px; padding:26px; border:1px solid #2A3648; text-align:center; }
                    .pill { display:inline-block; background:#1E3A5F; color:#A8C7FA; padding:4px 12px; border-radius:999px; font-size:12px; font-weight:600; }
                    h1 { font-size:21px; margin:12px 0 8px 0; color:#A8C7FA; }
                    p { font-size:13px; color:#9BA8B8; margin:0 0 18px 0; }
                    input { width:100%; box-sizing:border-box; padding:13px 16px; border-radius:14px; border:1px solid #3A4B63; background:#111722; color:#FFF; font-size:18px; text-align:center; letter-spacing:3px; font-family:monospace; }
                    button { width:100%; background:#A8C7FA; color:#082046; border:none; padding:13px 20px; border-radius:999px; font-weight:700; cursor:pointer; margin-top:14px; font-size:15px; }
                    #err { color:#F28B82; font-size:13px; margin-top:10px; min-height:18px; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <span class="pill">Protected Quick Drop</span>
                    <h1>Enter 6-Digit Quick Share PIN</h1>
                    <p>Scan the Quick Share QR code on the host device or enter the PIN displayed in Quick Share.</p>
                    <form id="authForm" method="POST" action="/drop/auth">
                      <input id="pinInput" type="password" name="pin" placeholder="000000" minlength="6" maxlength="64" pattern="[A-Za-z0-9_-]{6,64}" required autofocus/>
                      <button type="submit">Unlock Quick Drop</button>
                      <div id="err"></div>
                    </form>
                  </div>
                  <script nonce="$cspNonce">
                    document.getElementById('authForm').addEventListener('submit', async function(e) {
                      e.preventDefault();
                      const pin = document.getElementById('pinInput').value.trim();
                      const err = document.getElementById('err');
                      err.textContent = '';
                      try {
                        const res = await fetch('/drop/auth', {
                          method: 'POST',
                          headers: { 'Content-Type': 'application/json' },
                          body: JSON.stringify({ pin: pin })
                        });
                        if (res.ok) {
                          location.replace('/drop' + (location.hash || ''));
                        } else {
                          const data = await res.json().catch(() => ({}));
                          err.textContent = data.error || 'Invalid PIN';
                        }
                      } catch (ex) {
                        err.textContent = 'Network error';
                      }
                    });
                  </script>
                </body>
                </html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", lockHtml)
                .withWebDropSecurityHeaders(cspNonce)
        }

        val stagedItems = stagedQuickShareItemsProvider()
        val stagedSectionHtml = if (stagedItems.isEmpty()) {
            ""
        } else {
            val stagedRows = stagedItems.joinToString("\n") { item ->
                val sizeLabel = RemoteFileAndStreamServer.formatSizeMb(item.sizeBytes)
                val safeDisplay = escapeHtml(item.fileName)
                val shaBadge = if (item.sha256Hex.isNotBlank()) {
                    """<span class="fsize">SHA-256: ${escapeHtml(item.sha256Hex.take(10))}…</span>"""
                } else ""
                val tokenPath = "/quick/${java.net.URLEncoder.encode(item.shareToken, StandardCharsets.UTF_8.name())}"
                """<div class="file-row"><div class="fname">$safeDisplay <span class="fsize">$sizeLabel</span> $shaBadge</div><a class="dl-btn" href="$tokenPath">Download</a></div>"""
            }
            """
            <div class="hero">
              <h1 style="font-size:17px;margin-bottom:12px;">Selected Quick Share Files (${stagedItems.size})</h1>
              $stagedRows
            </div>
            """.trimIndent()
        }

        val dropDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).apply { mkdirs() }
        val files = dropDir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.take(40)
            .orEmpty()
        val fileRowsHtml = if (files.isEmpty()) {
            """<div class="empty">No files in Downloads/Bridge yet. Drop files above to send instantly.</div>"""
        } else {
            files.joinToString("\n") { file ->
                val encName = java.net.URLEncoder.encode(file.name, StandardCharsets.UTF_8.name())
                val sizeLabel = RemoteFileAndStreamServer.formatSizeMb(file.length())
                val safeDisplay = escapeHtml(file.name)
                """<div class="file-row"><div class="fname">$safeDisplay <span class="fsize">$sizeLabel</span></div><a class="dl-btn" href="/drop/download?name=$encName">Download</a></div>"""
            }
        }

        val useBasicCompat = basicCompatibilityModeEnabled && requestCompatMode
        val uploadSectionHtml = if (useBasicCompat) {
            """
            <div class="hero">
              <span class="pill">Basic Browser / iPhone Compatibility Mode (PIN-Locked)</span>
              <h1 style="margin-top:10px;">Bridge Web Drop</h1>
              <form method="POST" action="/drop/upload" enctype="multipart/form-data" style="margin-top:14px;">
                <input type="file" name="file" required style="color:#E5E9F0;margin-bottom:10px;"/>
                <br/>
                <button class="btn" type="submit">Upload File</button>
              </form>
            </div>
            """.trimIndent()
        } else {
            val compatLink = if (basicCompatibilityModeEnabled) {
                """<div style="margin-top:10px;font-size:12px;"><a href="/drop?compat=1" style="color:#8AB4F8;">Switch to Basic Browser / iPhone Compatibility Mode</a></div>"""
            } else ""
            """
            <div class="hero">
              <span class="pill">PIN &amp; WebCrypto SHA-256 Verified</span>
              <h1 style="margin-top:10px;">Bridge Web Drop</h1>
              <div id="dropZone" class="drop-zone">
                <div>Tap to select files or drag &amp; drop here</div>
                <input id="fileInput" type="file" multiple style="display:none"/>
                <button id="selectBtn" class="btn" type="button">Send Files to Device</button>
                <div id="status" class="prog"></div>
                $compatLink
              </div>
            </div>
            """.trimIndent()
        }

        val html = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8"/>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Bridge Quick Drop</title>
              <style>
                body { font-family: system-ui, -apple-system, Roboto, sans-serif; background:#0F141C; color:#E5E9F0; margin:0; padding:20px; }
                .wrap { max-width:640px; margin:0 auto; }
                .hero { background:#18202C; border-radius:24px; padding:22px; margin-bottom:16px; border:1px solid #2A3648; }
                h1 { font-size:22px; margin:0 0 6px 0; color:#A8C7FA; }
                .pill { display:inline-block; background:#1E3A5F; color:#A8C7FA; padding:4px 12px; border-radius:999px; font-size:12px; font-weight:600; }
                .drop-zone { border:2px dashed #4A658A; border-radius:20px; padding:28px 16px; text-align:center; margin-top:16px; background:#131A24; cursor:pointer; }
                .btn { background:#A8C7FA; color:#082046; border:none; padding:11px 20px; border-radius:999px; font-weight:700; cursor:pointer; margin-top:12px; font-size:14px; }
                .prog { margin-top:12px; font-size:13px; color:#8AB4F8; }
                .file-row { display:flex; justify-content:space-between; align-items:center; padding:12px 14px; background:#141C27; border-radius:14px; margin-bottom:8px; }
                .fname { font-size:14px; font-weight:500; word-break:break-all; padding-right:10px; }
                .fsize { color:#8E9BAE; font-size:12px; margin-left:6px; }
                .dl-btn { background:#233247; color:#A8C7FA; text-decoration:none; padding:7px 14px; border-radius:999px; font-size:13px; font-weight:600; white-space:nowrap; }
                .empty { color:#8E9BAE; font-size:13px; padding:12px 0; }
              </style>
            </head>
            <body>
              <div class="wrap">
                $uploadSectionHtml
                $stagedSectionHtml
                <div class="hero">
                  <h1 style="font-size:17px;margin-bottom:12px;">Shared Files (Downloads/Bridge)</h1>
                  $fileRowsHtml
                </div>
              </div>
              <script nonce="$cspNonce">
                let webCryptoFragmentKey = null;
                (async function initFragmentKey() {
                  try {
                    const hash = window.location.hash || '';
                    const m = hash.match(/[#&]k=([A-Za-z0-9_-]{16,128})/);
                    if (m && window.crypto && window.crypto.subtle) {
                      const b64 = m[1].replace(/-/g, '+').replace(/_/g, '/');
                      const raw = Uint8Array.from(atob(b64), c => c.charCodeAt(0));
                      if (raw.length === 16 || raw.length === 32) {
                        webCryptoFragmentKey = await window.crypto.subtle.importKey('raw', raw, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
                      }
                      history.replaceState(null, '', window.location.pathname + window.location.search);
                    }
                  } catch (e) {}
                })();
                async function computeSha256Hex(file) {
                  try {
                    if (!window.crypto || !window.crypto.subtle || file.size > 64 * 1024 * 1024) return '';
                    const buf = await file.arrayBuffer();
                    const hashBuf = await window.crypto.subtle.digest('SHA-256', buf);
                    return Array.from(new Uint8Array(hashBuf)).map(b => b.toString(16).padStart(2, '0')).join('');
                  } catch (e) { return ''; }
                }
                async function uploadFiles(files) {
                  if (!files || !files.length) return;
                  const st = document.getElementById('status');
                  for (let i = 0; i < files.length; i++) {
                    const f = files[i];
                    st.textContent = 'Hashing & sending ' + f.name + ' (' + (i + 1) + '/' + files.length + ')...';
                    const shaHex = await computeSha256Hex(f);
                    const headers = {
                      'Content-Type': 'application/octet-stream',
                      'X-Filename': encodeURIComponent(f.name)
                    };
                    if (shaHex) headers['X-Expected-Sha256'] = shaHex;
                    const res = await fetch('/drop/upload?filename=' + encodeURIComponent(f.name), {
                      method: 'POST',
                      headers: headers,
                      body: f
                    });
                    if (!res.ok) {
                      st.textContent = 'Upload failed: ' + (await res.text());
                      return;
                    }
                  }
                  st.textContent = 'Verified & sent ' + files.length + ' file(s) to Downloads/Bridge!';
                  setTimeout(() => location.reload(), 900);
                }
                const dz = document.getElementById('dropZone');
                const fi = document.getElementById('fileInput');
                if (dz && fi) {
                  dz.addEventListener('click', () => fi.click());
                  fi.addEventListener('change', () => uploadFiles(fi.files));
                }
              </script>
            </body>
            </html>
        """.trimIndent()
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            val queryKey = session.parameters?.get("key")?.firstOrNull()?.trim()
                ?: session.parameters?.get("pin")?.firstOrNull()?.trim()
            if (isValidPinFormat(queryKey) && quickDropAuthValidator(queryKey)) {
                addHeader("Set-Cookie", buildDropCookieHeader(queryKey!!))
            }
            withWebDropSecurityHeaders(cspNonce)
        }
    }

    private fun handleWebDropDownload(rawFileName: String?): Response {
        val cleanName = sanitizeFilename(rawFileName.orEmpty())
        val dropDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).canonicalFile
        val target = File(dropDir, cleanName).canonicalFile
        if ((target.canonicalPath != dropDir.path && !target.canonicalPath.startsWith(dropDir.path + File.separator)) ||
            !target.exists() || !target.isFile
        ) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found in Quick Drop folder")
        }
        val mime = RemoteFileAndStreamServer.guessMimeType(target.name)
        return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(target), target.length()).apply {
            addHeader("Content-Disposition", "attachment; filename=\"${sanitizeHeaderFilename(target.name)}\"")
        }
    }

    /**
     * XChaCha20-Poly1305 sealed resource endpoint (/api/resource?id=<sealed_token>).
     * Serves FILE, THUMBNAIL, MMS_PART, CONTACT_PHOTO, and MEDIA_URI tokens without exposing raw paths.
     */
    private fun handleSealedResource(session: IHTTPSession, sealedToken: String?): Response {
        if (sealedToken.isNullOrBlank()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing sealed resource id")
        }
        val activeSecret = sessionTokenProvider()?.takeIf { it.isNotBlank() }
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Session token unavailable")
        val expectedPeerId = expectedPeerIdProvider(session)
        val descriptor = SealedEndpointSigner.verifySealedResource(
            sealedToken = sealedToken,
            sessionSecret = activeSecret,
            expectedPeerId = expectedPeerId
        ) ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Invalid or expired resource token")

        return when (descriptor.kind) {
            ResourceKind.FILE -> handleStream(session, descriptor.targetPathOrUri)
            ResourceKind.THUMBNAIL -> handleThumbnail(descriptor.targetPathOrUri)
            ResourceKind.MMS_PART, ResourceKind.CONTACT_PHOTO, ResourceKind.MEDIA_URI -> {
                handleProxyUri(session, descriptor.targetPathOrUri)
            }
        }
    }

    private fun handleSealedProxyUriRequest(session: IHTTPSession, sealedToken: String?): Response {
        if (sealedToken.isNullOrBlank()) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Sealed resource id required")
        }
        val activeSecret = sessionTokenProvider()?.takeIf { it.isNotBlank() }
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Session token unavailable")
        val expectedPeerId = expectedPeerIdProvider(session)
        val descriptor = SealedEndpointSigner.verifySealedResource(
            sealedToken = sealedToken,
            sessionSecret = activeSecret,
            expectedPeerId = expectedPeerId
        ) ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Invalid or expired resource token")
        if (descriptor.kind !in setOf(ResourceKind.MMS_PART, ResourceKind.CONTACT_PHOTO, ResourceKind.MEDIA_URI)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Token type not permitted for proxy-uri")
        }
        return handleProxyUri(session, descriptor.targetPathOrUri)
    }

    private fun handleQuickShareDownload(token: String): Response {
        val item = quickShareResolver(token)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Instant Share token expired or not found")
        val stream = appContext.contentResolver.openInputStream(item.uri)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Shared file stream unavailable")
        val resp = if (item.sizeBytes > 0L) {
            newFixedLengthResponse(Response.Status.OK, item.mimeType, stream, item.sizeBytes)
        } else {
            newChunkedResponse(Response.Status.OK, item.mimeType, stream)
        }
        return resp.apply {
            addHeader("Content-Disposition", "attachment; filename=\"${sanitizeHeaderFilename(item.fileName)}\"")
            if (item.sha256Hex.isNotBlank()) {
                addHeader("X-Content-Sha256", item.sha256Hex)
            }
        }
    }

    private fun isLoopbackIp(ip: String): Boolean =
        ip == "127.0.0.1" || ip == "::1" || ip == "localhost" || ip.startsWith("127.")

    private fun normalizeIp(raw: String): String =
        com.omni.bridge.transport.CanonicalPeerResolver.normalizeClientIp(raw)

    private fun isFilesAccessAllowedForSession(session: IHTTPSession): Boolean {
        val rawIp = session.remoteIpAddress?.trim().orEmpty()
        val normalizedIp = normalizeIp(rawIp)
        if (isLoopbackIp(normalizedIp)) return true
        val peerId = peerIdByIpProvider(normalizedIp) ?: return false
        return isFilesAllowedForPeer(peerId)
    }

    private fun filesAccessDeniedResponse(): Response =
        newFixedLengthResponse(
            Response.Status.FORBIDDEN,
            "application/json",
            """{"error":"files_access_disabled"}"""
        )

    private fun isAuthorized(session: IHTTPSession): Boolean {
        val clientIp = normalizeIp(session.remoteIpAddress?.trim().orEmpty())
        if (clientIp.isEmpty()) return false
        val expectedToken = sessionTokenProvider()?.trim()
        val reqToken = session.headers["x-bridge-token"]?.trim()
        if (reqToken.isNullOrBlank() || expectedToken.isNullOrBlank()) return false

        val tokenMatches = MessageDigest.isEqual(
            reqToken.toByteArray(StandardCharsets.UTF_8),
            expectedToken.toByteArray(StandardCharsets.UTF_8)
        )
        if (!tokenMatches) return false

        val authorizedIps = authorizedPeerIpsProvider().map { normalizeIp(it) }.toSet()
        if (authorizedIps.isEmpty()) return false
        return clientIp in authorizedIps || isLoopbackIp(clientIp)
    }

    private fun handleList(rawPath: String?, rawBucket: String? = null): Response {
        val primaryRoot = runCatching { rootProvider().canonicalFile }.getOrElse {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Ask host or receiver to allow file access")
        }
        val canListPrimary = runCatching { primaryRoot.listFiles() != null }.getOrDefault(false)
        val root = if (canListPrimary) {
            primaryRoot
        } else {
            val fallback = RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).canonicalFile
            if (!rawPath.isNullOrBlank()) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Ask host or receiver to allow file access")
            }
            fallback
        }
        val secret = sessionTokenProvider()?.takeIf { it.isNotBlank() }
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Session token unavailable")
        val bucketFilter = rawBucket?.let {
            runCatching { MediaBucketFilter.valueOf(it.uppercase()) }.getOrNull()
        } ?: MediaBucketFilter.ALL

        if (bucketFilter != MediaBucketFilter.ALL) {
            val stat = runCatching { StatFs(root.absolutePath) }.getOrNull()
            val freeBytes = (stat?.availableBytes?.takeIf { it > 0L } ?: root.usableSpace).coerceAtLeast(1024L * 1024L)
            val totalBytes = (stat?.totalBytes?.takeIf { it > 0L } ?: root.totalSpace).coerceAtLeast(freeBytes)
            val extRoot = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
            val bucketEntries = runCatching {
                mediaStoreEngine.queryMediaBucketEntries(
                    bucketFilter = bucketFilter,
                    sessionSecret = secret
                )
            }.getOrElse {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Ask host or receiver to allow file access")
            }.map { entry ->
                val canonEntry = runCatching { File(entry.path).canonicalFile }.getOrNull()
                val relBase = if (extRoot != null && canonEntry != null &&
                    (canonEntry.path == extRoot.path || canonEntry.path.startsWith(extRoot.path + File.separator))
                ) extRoot else root
                val rel = canonEntry?.relativeToOrSelf(relBase)?.path?.replace('\\', '/') ?: entry.path
                entry.copy(path = rel)
            }
            val payload = RemoteDirectoryListing(
                currentPath = "",
                parentPath = null,
                freeSpaceBytes = freeBytes,
                totalSpaceBytes = totalBytes,
                entries = bucketEntries,
                mediaRevision = mediaStoreEngine.getMediaStoreRevision()
            )
            return newFixedLengthResponse(Response.Status.OK, "application/json", PacketCodec.json.encodeToString(payload))
        }

        val targetDir = resolveSafeFile(root, rawPath)
        if (!targetDir.exists() || !targetDir.isDirectory) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Directory not found")
        }
        val listedFiles = runCatching { targetDir.listFiles() }.getOrNull()
            ?: return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Ask host or receiver to allow file access")
        val stat = runCatching { StatFs(targetDir.absolutePath) }.getOrNull()
        val freeBytes = (stat?.availableBytes?.takeIf { it > 0L } ?: targetDir.usableSpace).coerceAtLeast(1024L * 1024L)
        val totalBytes = (stat?.totalBytes?.takeIf { it > 0L } ?: targetDir.totalSpace).coerceAtLeast(freeBytes)

        val directChildren = listedFiles.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            .map { file ->
                val rel = file.canonicalFile.relativeToOrSelf(root).path.replace('\\', '/')
                val isDir = file.isDirectory
                val mime = if (isDir) "inode/directory" else RemoteFileAndStreamServer.guessMimeType(file.name)
                val childCount = if (isDir) runCatching { file.list()?.size ?: 0 }.getOrDefault(0) else 0
                val sealedRes = SealedEndpointSigner.sealFileToken(
                    sessionSecret = secret,
                    targetPathOrUri = rel,
                    mimeType = mime
                )
                val sealedThumb = if (!isDir && SealedEndpointSigner.isThumbnailSupportedMime(mime)) {
                    SealedEndpointSigner.sealThumbnailToken(
                        sessionSecret = secret,
                        targetPathOrUri = rel,
                        mimeType = "image/webp"
                    )
                } else ""
                RemoteFileEntry(
                    name = file.name,
                    path = rel,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else file.length(),
                    lastModified = file.lastModified(),
                    mimeType = mime,
                    childCount = childCount,
                    bucketName = targetDir.name,
                    sealedResourceToken = sealedRes,
                    sealedThumbnailToken = sealedThumb
                )
            }.orEmpty()

        val mediaFallback = mediaStoreEngine.queryDirectoryFallbackEntries(
            directoryFile = targetDir,
            rootDir = root,
            sessionSecret = secret,
            compactForBluetooth = false,
            limit = 400
        )

        val mergedMap = LinkedHashMap<String, RemoteFileEntry>()
        directChildren.forEach { entry ->
            mergedMap[entry.path] = entry
        }
        mediaFallback.forEach { fallbackEntry ->
            val existing = mergedMap[fallbackEntry.path]
            if (existing == null) {
                mergedMap[fallbackEntry.path] = fallbackEntry
            } else if (existing.isDirectory && existing.childCount == 0 && fallbackEntry.childCount > 0) {
                mergedMap[fallbackEntry.path] = existing.copy(childCount = fallbackEntry.childCount)
            }
        }
        val children = mergedMap.values.sortedWith(
            compareBy<RemoteFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }
        )

        val curRel = targetDir.relativeToOrSelf(root).path.replace('\\', '/').let { if (it == ".") "" else it }
        val parRel = if (targetDir == root) null else targetDir.parentFile?.canonicalFile?.relativeToOrSelf(root)?.path?.replace('\\', '/')?.let { if (it == ".") "" else it }
        val payload = RemoteDirectoryListing(curRel, parRel, freeBytes, totalBytes, children, mediaStoreEngine.getMediaStoreRevision())
        return newFixedLengthResponse(Response.Status.OK, "application/json", PacketCodec.json.encodeToString(payload))
    }

    private fun handleDownload(rawPath: String?): Response {
        val root = rootProvider().canonicalFile
        val isContentUri = rawPath?.trim()?.startsWith("content://") == true
        val file = if (isContentUri) null else resolveSafeFile(root, rawPath)
        if (file != null && file.exists() && file.isFile && file.canRead()) {
            val mime = RemoteFileAndStreamServer.guessMimeType(file.name)
            return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(file), file.length()).apply {
                addHeader("Content-Disposition", "attachment; filename=\"${sanitizeHeaderFilename(file.name)}\"")
                addHeader("Accept-Ranges", "bytes")
            }
        }
        val mediaItem = mediaStoreEngine.resolveMediaStoreItem(root, rawPath)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
        val resolver = appContext.contentResolver
        val afd = runCatching { resolver.openAssetFileDescriptor(mediaItem.uri, "r") }.getOrNull()
        val len = afd?.length?.takeIf { it >= 0L }
            ?: runCatching { afd?.parcelFileDescriptor?.statSize ?: -1L }.getOrDefault(-1L).takeIf { it >= 0L }
            ?: mediaItem.sizeBytes.takeIf { it >= 0L }
            ?: -1L
        val stream = if (afd != null) {
            AssetFileDescriptor.AutoCloseInputStream(afd)
        } else {
            resolver.openInputStream(mediaItem.uri)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File stream unavailable")
        }
        val response = if (len >= 0L) {
            newFixedLengthResponse(Response.Status.OK, mediaItem.mimeType, stream, len)
        } else {
            newChunkedResponse(Response.Status.OK, mediaItem.mimeType, stream)
        }
        return response.apply {
            addHeader("Content-Disposition", "attachment; filename=\"${sanitizeHeaderFilename(mediaItem.displayName)}\"")
            addHeader("Accept-Ranges", "bytes")
        }
    }

    private fun handleThumbnail(rawPath: String?): Response {
        val root = rootProvider().canonicalFile
        val isContentUri = rawPath?.trim()?.startsWith("content://") == true
        val file = if (isContentUri) null else resolveSafeFile(root, rawPath)
        if (file != null && file.exists() && file.isFile && file.canRead()) {
            val mime = RemoteFileAndStreamServer.guessMimeType(file.name)
            if (!SealedEndpointSigner.isThumbnailSupportedMime(mime)) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Unsupported media type for thumbnail")
            }
            val bytes = thumbnailEngine.getThumbnailBytes(file, mime)
            if (bytes != null) {
                return newFixedLengthResponse(Response.Status.OK, "image/webp", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                    addHeader("Cache-Control", "max-age=86400")
                }
            }
        }
        val mediaItem = mediaStoreEngine.resolveMediaStoreItem(root, rawPath)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
        if (!SealedEndpointSigner.isThumbnailSupportedMime(mediaItem.mimeType)) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Unsupported media type for thumbnail")
        }
        val jpegBytes = mediaStoreEngine.loadThumbnailJpegBytes(mediaItem.uri.toString(), 256)
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Thumbnail unavailable")
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(jpegBytes), jpegBytes.size.toLong()).apply {
            addHeader("Cache-Control", "max-age=86400")
        }
    }

    /**
     * Receive-Only Assignment Drop-Box (`POST /dropbox/upload` into `filesDir/group_dropbox/<sessionId>/`).
     * Strictly bounded by `Content-Length` so NanoHTTPD keep-alive connections remain clean,
     * with zero read/list access to `/api/list` or `/files/`.
     */
    private fun handleDropboxUpload(
        session: IHTTPSession,
        querySessionId: String?,
        queryFilename: String?
    ): Response {
        val rawSessionId = session.headers["x-dropbox-session"]?.trim()?.takeIf { it.isNotBlank() }
            ?: querySessionId?.trim()?.takeIf { it.isNotBlank() }
            ?: "default"
        val safeSessionId = rawSessionId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64).ifBlank { "default" }

        val dropboxRoot = File(appContext.filesDir, "group_dropbox").canonicalFile
        dropboxRoot.mkdirs()
        val sessionDir = File(dropboxRoot, safeSessionId).canonicalFile
        if (!sessionDir.path.startsWith(dropboxRoot.path + File.separator)) {
            throw SecurityException("Invalid dropbox session path")
        }
        sessionDir.mkdirs()

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength <= 0L) {
            return newFixedLengthResponse(
                Response.Status.BAD_REQUEST,
                MIME_PLAINTEXT,
                "CONTENT_LENGTH_REQUIRED: Positive Content-Length header required"
            )
        }
        if (contentLength > MAX_DROPBOX_UPLOAD_BYTES) {
            return newFixedLengthResponse(
                Response.Status.BAD_REQUEST,
                MIME_PLAINTEXT,
                "PAYLOAD_TOO_LARGE: Exceeds 100 MB drop-box limit"
            )
        }

        val rawHeaderName = session.headers["x-filename"]?.let {
            runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrDefault(it)
        }
        val safeName = sanitizeFilename(
            rawHeaderName?.takeIf { it.isNotBlank() }
                ?: queryFilename?.takeIf { it.isNotBlank() }
                ?: "submission_${System.currentTimeMillis()}.bin"
        )

        val availableBytes = runCatching {
            StatFs(sessionDir.absolutePath).availableBytes.takeIf { it > 0L }
        }.getOrNull() ?: sessionDir.usableSpace
        val safetyReserveBytes = 10L * 1024L * 1024L
        if (availableBytes < contentLength + safetyReserveBytes) {
            onInsufficientStorageError(safeName, contentLength, availableBytes)
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "INSUFFICIENT_STORAGE: Receiver storage full"
            )
        }

        val dest = resolveUniqueFileInDir(sessionDir, safeName).canonicalFile
        if (!dest.path.startsWith(sessionDir.path + File.separator)) {
            throw SecurityException("Invalid dropbox destination path")
        }

        var bytesWritten = 0L
        try {
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = session.inputStream.read(buffer, 0, toRead)
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                    bytesWritten += n
                    remaining -= n
                }
                out.flush()
            }
        } catch (ioe: IOException) {
            runCatching { dest.delete() }
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "DROPBOX_WRITE_FAILED: ${ioe.message}"
            )
        }

        val payload = JSONObject().apply {
            put("status", "ok")
            put("sessionId", safeSessionId)
            put("fileName", dest.name)
            put("bytesWritten", bytesWritten)
        }.toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json", payload)
    }

    private fun resolveUniqueFileInDir(dir: File, safeName: String): File {
        val candidate = File(dir, safeName)
        if (!candidate.exists()) return candidate
        val dotIdx = safeName.lastIndexOf('.')
        val base = if (dotIdx > 0) safeName.substring(0, dotIdx) else safeName
        val ext = if (dotIdx > 0) safeName.substring(dotIdx) else ""
        var counter = 1
        while (true) {
            val numbered = File(dir, "$base ($counter)$ext")
            if (!numbered.exists()) return numbered
            counter++
        }
    }

    private fun isQuarantinedExecutableName(fileName: String): Boolean =
        isDangerousExecutableFileName(fileName)

    private fun handleUpload(
        session: IHTTPSession,
        rawTargetDir: String?,
        queryFilename: String?,
        isUntrustedQuickDrop: Boolean = false
    ): Response {
        val rawHeaderName = session.headers["x-filename"]?.let {
            runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrDefault(it)
        }
        val safeName = sanitizeFilename(
            rawHeaderName?.takeIf { it.isNotBlank() }
                ?: queryFilename?.takeIf { it.isNotBlank() }
                ?: "upload_${System.currentTimeMillis()}.bin"
        )
        // Always quarantine uploads from unsaved Quick Drop clients or executable extensions to prevent public Wi-Fi malware injection
        val needsApproval = requireUserApprovalProvider() || isUntrustedQuickDrop || isQuarantinedExecutableName(safeName)
        val root = rootProvider().canonicalFile
        val cleanTargetDir = rawTargetDir?.trim()?.takeUnless { it.isBlank() || it.startsWith("__BUCKET__:") }
        val defaultDestDir = if (needsApproval) {
            File(appContext.getExternalFilesDir("pending_incoming") ?: appContext.filesDir, "incoming").apply { mkdirs() }
        } else if (cleanTargetDir == null) {
            RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).apply { mkdirs() }
        } else {
            val candidate = runCatching {
                resolveSafeFile(root, cleanTargetDir).apply { if (!exists()) mkdirs() }
            }.getOrNull()
            if (candidate != null && candidate.isDirectory && candidate.canWrite()) {
                candidate
            } else {
                RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).apply { mkdirs() }
            }
        }

        if (!defaultDestDir.isDirectory) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Target is not a directory")
        }

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L
        val resumeOffset = session.headers["x-resume-offset"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val expectedSha256Hex = session.headers["x-expected-sha256"]?.trim()?.lowercase().orEmpty()
        if (resumeOffset > 0L && expectedSha256Hex.length != 64) {
            return newFixedLengthResponse(
                Response.Status.BAD_REQUEST,
                MIME_PLAINTEXT,
                "SHA256_REQUIRED: X-Expected-Sha256 header required when X-Resume-Offset > 0"
            )
        }

        // Pre-write Storage Space Check (Keep 10 MB safety floor so Receiver never crashes on full storage!)
        val availableBytes = runCatching {
            StatFs(defaultDestDir.absolutePath).availableBytes.takeIf { it > 0L }
        }.getOrNull() ?: defaultDestDir.usableSpace
        val safetyReserveBytes = 10L * 1024L * 1024L
        if (contentLength > 0L && availableBytes < (contentLength + safetyReserveBytes)) {
            onInsufficientStorageError(safeName, contentLength, availableBytes)
            val neededMb = (contentLength / (1024L * 1024L)).coerceAtLeast(1L)
            val freeMb = (availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "INSUFFICIENT_STORAGE: Receiver storage full (Need ${neededMb}MB, Free ${freeMb}MB)"
            )
        }

        val contentType = session.headers["content-type"].orEmpty()
        val outFile = File(defaultDestDir, safeName)
        val existedBeforeResume = resumeOffset > 0L && outFile.exists()
        val maxWritableBytes = (availableBytes - safetyReserveBytes).coerceAtLeast(0L)
        var bytesWritten = 0L
        val sha256Digest = MessageDigest.getInstance("SHA-256")

        try {
            if (contentType.startsWith("multipart/form-data", ignoreCase = true)) {
                if (contentLength > 0L && contentLength > maxWritableBytes) {
                    onInsufficientStorageError(safeName, contentLength, availableBytes)
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "INSUFFICIENT_STORAGE: Receiver storage full")
                }
                val tempFiles = HashMap<String, String>()
                session.parseBody(tempFiles)
                val firstPart = tempFiles.entries.firstOrNull()
                    ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Empty payload")
                val partFile = File(firstPart.value)
                try {
                    if (partFile.length() + safetyReserveBytes > availableBytes) {
                        onInsufficientStorageError(safeName, partFile.length(), availableBytes)
                        return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "INSUFFICIENT_STORAGE: Receiver storage full")
                    }
                    partFile.inputStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                            while (true) {
                                val n = input.read(buffer)
                                if (n <= 0) break
                                sha256Digest.update(buffer, 0, n)
                                output.write(buffer, 0, n)
                                bytesWritten += n
                            }
                        }
                    }
                } finally {
                    runCatching { partFile.delete() }
                }
            } else {
                if (resumeOffset > 0L && (!outFile.exists() || outFile.length() < resumeOffset)) {
                    return newFixedLengthResponse(
                        Response.Status.BAD_REQUEST,
                        MIME_PLAINTEXT,
                        "INVALID_RESUME_OFFSET: Target file does not contain requested resume offset"
                    )
                }
                RandomAccessFile(outFile, "rw").use { raf ->
                    if (resumeOffset > 0L) {
                        raf.seek(0L)
                        val prefixBuf = ByteArray(RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                        var prefixRemaining = resumeOffset
                        while (prefixRemaining > 0L) {
                            val toRead = minOf(prefixBuf.size.toLong(), prefixRemaining).toInt()
                            val n = raf.read(prefixBuf, 0, toRead)
                            if (n <= 0) break
                            sha256Digest.update(prefixBuf, 0, n)
                            prefixRemaining -= n
                        }
                        raf.seek(resumeOffset)
                    } else {
                        raf.setLength(0L)
                        raf.seek(0L)
                    }
                    val buffer = ByteArray(RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                    var remaining = contentLength
                    while (remaining != 0L) {
                        val maxToRead = if (remaining > 0L) minOf(buffer.size.toLong(), remaining).toInt() else buffer.size
                        val n = session.inputStream.read(buffer, 0, maxToRead)
                        if (n <= 0) break
                        if (contentLength <= 0L && (bytesWritten + n) > maxWritableBytes) {
                            throw IOException("ENOSPC: Upload exceeded available storage reserve")
                        }
                        sha256Digest.update(buffer, 0, n)
                        raf.write(buffer, 0, n)
                        bytesWritten += n
                        if (remaining > 0L) remaining -= n
                    }
                    if (resumeOffset > 0L) {
                        raf.setLength(resumeOffset + bytesWritten)
                    }
                }
            }
        } catch (ioe: IOException) {
            Log.w("AuthNanoHttpServer", "Disk write failed for $safeName: ${ioe.message}")
            if (resumeOffset == 0L) runCatching { outFile.delete() }
            val msg = ioe.message.orEmpty()
            val isNoSpace = msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space", ignoreCase = true) ||
                availableBytes < safetyReserveBytes
            if (isNoSpace) {
                onInsufficientStorageError(safeName, contentLength.coerceAtLeast(bytesWritten), availableBytes)
                return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    MIME_PLAINTEXT,
                    "INSUFFICIENT_STORAGE: Write aborted ($msg)"
                )
            }
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                MIME_PLAINTEXT,
                "WRITE_FAILED: $msg"
            )
        }

        val totalFinalSize = outFile.length()
        val computedSha256Hex = sha256Digest.digest().joinToString("") { "%02x".format(it) }
        if (expectedSha256Hex.isNotBlank() || resumeOffset > 0L) {
            val matches = expectedSha256Hex.length == 64 && MessageDigest.isEqual(
                expectedSha256Hex.toByteArray(StandardCharsets.UTF_8),
                computedSha256Hex.toByteArray(StandardCharsets.UTF_8)
            )
            if (!matches) {
                if (!existedBeforeResume) {
                    runCatching { outFile.delete() }
                }
                return newFixedLengthResponse(
                    Response.Status.BAD_REQUEST,
                    MIME_PLAINTEXT,
                    "SHA256_MISMATCH: Uploaded file failed integrity verification"
                )
            }
        }
        val resolvedMime = RemoteFileAndStreamServer.guessMimeType(safeName)
        if (!needsApproval) {
            runCatching {
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(outFile.absolutePath),
                    arrayOf(resolvedMime),
                    null
                )
            }
        }
        onIncomingFileSaved(
            safeName,
            resolvedMime,
            totalFinalSize,
            outFile,
            needsApproval
        )

        val result = UploadResultResponse("ok", outFile.canonicalPath, totalFinalSize)
        return newFixedLengthResponse(Response.Status.OK, "application/json", PacketCodec.json.encodeToString(result)).apply {
            if (computedSha256Hex.isNotBlank()) {
                addHeader("X-Content-Sha256", computedSha256Hex)
            }
        }
    }

    private fun handleStream(session: IHTTPSession, rawPath: String?): Response {
        val root = rootProvider().canonicalFile
        val isContentUri = rawPath?.trim()?.startsWith("content://") == true
        val file = if (isContentUri) null else resolveSafeFile(root, rawPath)
        if (file == null || !file.exists() || !file.isFile || !file.canRead()) {
            val mediaItem = mediaStoreEngine.resolveMediaStoreItem(root, rawPath)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Media file not found")
            return handleProxyUri(session, mediaItem.uri.toString())
        }

        val fileLen = file.length()
        val mime = RemoteFileAndStreamServer.guessMimeType(file.name)
        val rangeHeader = session.headers["range"]?.trim()

        if (rangeHeader.isNullOrEmpty() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(file), fileLen).apply {
                addHeader("Accept-Ranges", "bytes")
                addHeader("ETag", "\"${file.lastModified()}-$fileLen\"")
            }
        }

        val rangeSpec = rangeHeader.substringAfter("=", "").substringBefore(",").trim()
        val parsedRange = RemoteFileAndStreamServer.parseByteRange(rangeSpec, fileLen)
            ?: return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "Range not satisfiable").apply {
                addHeader("Content-Range", "bytes */$fileLen")
            }

        val (startByte, endByte) = parsedRange
        val sliceLen = (endByte - startByte) + 1L
        val raf = RandomAccessFile(file, "r").apply { seek(startByte) }
        return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, BoundedRandomAccessInputStream(raf, sliceLen), sliceLen).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Range", "bytes $startByte-$endByte/$fileLen")
            addHeader("ETag", "\"${file.lastModified()}-$fileLen\"")
        }
    }

    private fun handleProxyUri(session: IHTTPSession, rawUriParam: String?): Response {
        if (rawUriParam.isNullOrBlank()) return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing uri param")
        val decoded = runCatching { URLDecoder.decode(rawUriParam, StandardCharsets.UTF_8.name()) }.getOrDefault(rawUriParam)
        val contentUri = Uri.parse(decoded)
        if (!contentUri.scheme.equals("content", ignoreCase = true)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Only content:// URIs permitted")
        }
        val resolver = appContext.contentResolver
        val resolvedMime = resolver.getType(contentUri) ?: RemoteFileAndStreamServer.guessMimeType(contentUri.lastPathSegment ?: "stream.mp4")
        val afd = resolver.openAssetFileDescriptor(contentUri, "r")
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Content URI not found")

        val totalLen = afd.length.takeIf { it >= 0L } ?: runCatching { afd.parcelFileDescriptor.statSize }.getOrDefault(-1L)
        val rangeHeader = session.headers["range"]?.trim()

        if (rangeHeader.isNullOrEmpty() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            val isChunked = totalLen < 0L
            return (if (isChunked) newChunkedResponse(Response.Status.OK, resolvedMime, afd.createInputStream())
            else newFixedLengthResponse(Response.Status.OK, resolvedMime, afd.createInputStream(), totalLen)).apply {
                addHeader("Accept-Ranges", "bytes")
            }
        }

        if (totalLen <= 0L) {
            afd.close()
            return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "Unknown total length")
        }

        val rangeSpec = rangeHeader.substringAfter("=", "").substringBefore(",").trim()
        val parsedRange = RemoteFileAndStreamServer.parseByteRange(rangeSpec, totalLen)
        if (parsedRange == null) {
            afd.close()
            return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "Range not satisfiable").apply {
                addHeader("Content-Range", "bytes */$totalLen")
            }
        }

        val (startByte, endByte) = parsedRange
        val sliceLen = (endByte - startByte) + 1L
        val stream = BoundedAssetFileDescriptorInputStream(afd, startByte, sliceLen)
        return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, resolvedMime, stream, sliceLen).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Range", "bytes $startByte-$endByte/$totalLen")
        }
    }

    private fun resolveSafeFile(root: File, rawPath: String?): File {
        val rootCanon = root.canonicalFile
        if (rawPath.isNullOrBlank()) return rootCanon
        val downloadsRoot = runCatching { RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).canonicalFile }.getOrNull()
        val allowedRoots = listOfNotNull(rootCanon, downloadsRoot).distinctBy { it.path }

        val trimmed = rawPath.trim()
        val candidates = if (File(trimmed).isAbsolute) {
            listOf(File(trimmed))
        } else {
            listOf(File(rootCanon, trimmed))
        }.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .filter { cand ->
                allowedRoots.any { allowed ->
                    cand.path == allowed.path || cand.path.startsWith(allowed.path + File.separator)
                }
            }

        if (candidates.isEmpty()) throw SecurityException("Access outside root denied")
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }

    private fun sanitizeFilename(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\').ifBlank { "upload.bin" }

    companion object {
        private val PIN_REGEX = Regex("^[A-Za-z0-9_-]{6,64}$")
        private const val IDLE_AUTO_STOP_MS = 5L * 60L * 1000L
        private const val MAX_DROPBOX_UPLOAD_BYTES = 100L * 1024L * 1024L
        private const val MAX_DROP_AUTH_FAILURES = 5
        private const val DROP_AUTH_WINDOW_MS = 120_000L
        private const val DROP_AUTH_LOCKOUT_MS = 60_000L

        fun isDangerousExecutableFileName(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext in setOf("apk", "apks", "xapk", "dex", "jar", "so", "sh", "elf", "bat", "cmd", "exe", "msi", "vbs", "ps1")
        }

        internal fun buildDropCookieHeader(token: String, isTlsActive: Boolean): String =
            buildString {
                append("sb_drop_key=").append(token).append("; Path=/; HttpOnly; SameSite=Strict")
                if (isTlsActive) {
                    append("; Secure")
                }
            }
    }
}

class BoundedRandomAccessInputStream(
    private val raf: RandomAccessFile,
    private var remaining: Long
) : InputStream() {
    private val oneByte = ByteArray(1)
    override fun read(): Int = if (remaining <= 0L) -1 else if (read(oneByte, 0, 1) == 1) (oneByte[0].toInt() and 0xFF) else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val n = raf.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
    override fun close() { runCatching { raf.close() }; super.close() }
}

class BoundedAssetFileDescriptorInputStream(
    private val afd: AssetFileDescriptor,
    startOffset: Long,
    private var remaining: Long
) : InputStream() {
    private val delegate: FileInputStream = afd.createInputStream()
    private val oneByte = ByteArray(1)
    init {
        if (startOffset > 0L) {
            val sought = runCatching { delegate.channel.position(afd.startOffset + startOffset); true }.getOrDefault(false)
            if (!sought) {
                var toSkip = startOffset
                while (toSkip > 0L) {
                    val skipped = delegate.skip(toSkip)
                    if (skipped <= 0L) break
                    toSkip -= skipped
                }
            }
        }
    }
    override fun read(): Int = if (remaining <= 0L) -1 else if (read(oneByte, 0, 1) == 1) (oneByte[0].toInt() and 0xFF) else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val n = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
    override fun close() {
        runCatching { delegate.close() }
        runCatching { afd.close() }
        super.close()
    }
}
