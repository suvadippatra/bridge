package com.omni.bridge

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.files.OfflineFileTransferQueue
import com.omni.bridge.files.QueuedTransferStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteFileAndStreamServerTest {

    private lateinit var context: Context
    private lateinit var tempRoot: File
    private lateinit var server: RemoteFileAndStreamServer
    private var elevationTriggeredCount = 0

    companion object {
        private const val TEST_SESSION_TOKEN = "test-remote-file-server-token"
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = File(context.cacheDir, "bridge_http_test_${System.nanoTime()}").apply {
            mkdirs()
        }
        elevationTriggeredCount = 0
        server = RemoteFileAndStreamServer(
            context = context,
            port = 0, // ephemeral free port for parallel-safe testing
            storageRootProvider = { tempRoot },
            onRequestHighBandwidthElevation = { elevationTriggeredCount++ },
            sessionTokenProvider = { TEST_SESSION_TOKEN },
            authorizedPeerIpsProvider = { setOf("127.0.0.1") }
        )
        assertTrue(server.startServer("127.0.0.1"))
    }

    @After
    fun tearDown() {
        server.destroy()
        tempRoot.deleteRecursively()
    }

    @Test
    fun `list endpoint returns files folders and storage metrics`() = runBlocking {
        File(tempRoot, "Movies").mkdirs()
        val movieFile = File(tempRoot, "sample_movie.mp4").apply {
            writeBytes(ByteArray(2048) { (it % 251).toByte() })
        }

        val port = server.getListeningPort()
        val result = server.fetchRemoteDirectory("127.0.0.1", port, "")
        assertTrue(result.isSuccess)

        val listing = result.getOrThrow()
        assertEquals("", listing.currentPath)
        assertNull(listing.parentPath)
        assertTrue(listing.freeSpaceBytes > 0L)
        assertEquals(2, listing.entries.size)

        val folderEntry = listing.entries.first { it.isDirectory }
        assertEquals("Movies", folderEntry.name)

        val fileEntry = listing.entries.first { !it.isDirectory }
        assertEquals(movieFile.name, fileEntry.name)
        assertEquals(2048L, fileEntry.sizeBytes)
        assertEquals("video/mp4", fileEntry.mimeType)
    }

    @Test
    fun `upload and download round-trip preserves exact binary payload`() = runBlocking {
        val port = server.getListeningPort()
        val sourcePayload = ByteArray(12_345) { ((it * 31 + 7) and 0xFF).toByte() }
        val localSource = File(context.cacheDir, "upload_source.bin").apply {
            writeBytes(sourcePayload)
        }
        val downloadDest = File(context.cacheDir, "downloaded_copy.bin")

        try {
            val uploadRes = server.uploadFile(
                peerHost = "127.0.0.1",
                peerPort = port,
                remoteTargetDir = "Uploads",
                localFile = localSource
            )
            assertTrue(uploadRes.isSuccess)
            assertEquals(12_345L, uploadRes.getOrThrow().bytesWritten)

            val uploadedOnServer = File(tempRoot, "Uploads/upload_source.bin")
            assertTrue(uploadedOnServer.exists())
            assertArrayEquals(sourcePayload, uploadedOnServer.readBytes())

            val downloadRes = server.downloadFile(
                peerHost = "127.0.0.1",
                peerPort = port,
                remotePath = "Uploads/upload_source.bin",
                destinationFile = downloadDest
            )
            assertTrue(downloadRes.isSuccess)
            assertArrayEquals(sourcePayload, downloadDest.readBytes())
        } finally {
            localSource.delete()
            downloadDest.delete()
        }
    }

    @Test
    fun `stream endpoint serves HTTP 206 Partial Content for Range bytes requests`() {
        val totalSize = 10_000
        val expectedBytes = ByteArray(totalSize) { (it % 199).toByte() }
        File(tempRoot, "cinema.mp4").writeBytes(expectedBytes)

        val port = server.getListeningPort()
        val streamUrl = server.buildStreamUrl("127.0.0.1", port, "cinema.mp4")

        val startOffset = 2500
        val endOffset = 4999
        val expectedSliceLen = endOffset - startOffset + 1

        val conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-Bridge-Token", TEST_SESSION_TOKEN)
            setRequestProperty("Range", "bytes=$startOffset-$endOffset")
        }

        try {
            assertEquals(HttpURLConnection.HTTP_PARTIAL, conn.responseCode)
            assertEquals("bytes", conn.getHeaderField("Accept-Ranges"))
            assertEquals(
                "bytes $startOffset-$endOffset/$totalSize",
                conn.getHeaderField("Content-Range")
            )
            val slice = conn.inputStream.use { it.readBytes() }
            assertEquals(expectedSliceLen, slice.size)
            assertArrayEquals(
                expectedBytes.copyOfRange(startOffset, endOffset + 1),
                slice
            )
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `proxy-uri endpoint serves HTTP 206 Partial Content via ContentResolver openAssetFileDescriptor`() {
        val totalSize = 8_192
        val expectedBytes = ByteArray(totalSize) { ((it * 13 + 3) and 0xFF).toByte() }
        val pickedFile = File(context.cacheDir, "picked_local_video_${System.nanoTime()}.mp4").apply {
            writeBytes(expectedBytes)
        }
        val authority = "com.omni.bridge.test.proxyuri"
        val testProvider = object : android.content.ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): android.database.Cursor? = null
            override fun getType(uri: Uri): String = "video/mp4"
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(
                uri: Uri,
                values: android.content.ContentValues?,
                selection: String?,
                selectionArgs: Array<out String>?
            ): Int = 0
            override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor =
                android.os.ParcelFileDescriptor.open(
                    pickedFile,
                    android.os.ParcelFileDescriptor.MODE_READ_ONLY
                )
            override fun openAssetFile(uri: Uri, mode: String): android.content.res.AssetFileDescriptor {
                val pfd = openFile(uri, mode)
                return android.content.res.AssetFileDescriptor(pfd, 0L, pickedFile.length())
            }
        }
        testProvider.attachInfo(
            context,
            android.content.pm.ProviderInfo().apply {
                this.authority = authority
                this.exported = true
            }
        )
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, testProvider)

        val port = server.getListeningPort()
        val pickedUri = Uri.parse("content://$authority/${pickedFile.name}")
        val proxyUrl = server.buildProxyUriStreamUrl("127.0.0.1", port, pickedUri)

        val startOffset = 1024
        val endOffset = 3071
        val expectedSliceLen = endOffset - startOffset + 1

        val conn = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-Bridge-Token", TEST_SESSION_TOKEN)
            setRequestProperty("Range", "bytes=$startOffset-$endOffset")
        }

        try {
            assertEquals(HttpURLConnection.HTTP_PARTIAL, conn.responseCode)
            assertEquals("bytes", conn.getHeaderField("Accept-Ranges"))
            assertEquals(
                "bytes $startOffset-$endOffset/$totalSize",
                conn.getHeaderField("Content-Range")
            )
            val slice = conn.inputStream.use { it.readBytes() }
            assertEquals(expectedSliceLen, slice.size)
            assertArrayEquals(
                expectedBytes.copyOfRange(startOffset, endOffset + 1),
                slice
            )
        } finally {
            conn.disconnect()
            pickedFile.delete()
        }
    }

    @Test
    fun `opening FileExplorer when only Bluetooth is connected stays on Bluetooth until heavy transfer elevates`() {
        val btOnlyPeer = PeerDeviceState(
            deviceId = "node-tablet",
            deviceName = "Bagged Tablet",
            batteryPct = 88,
            tempCelsius = 31.0f,
            isCharging = false,
            isBackpackMode = true,
            activeTransport = TransportType.BLUETOOTH_RFCOMM,
            ipAddress = null
        )
        val health = TransportHealthState(
            isStarted = true,
            bluetoothConnectedCount = 1,
            tcpConnectedCount = 0
        )

        server.onFileExplorerOpened(listOf(btOnlyPeer), health)

        // Lightweight directory browsing over Bluetooth must NOT force Wi-Fi elevation
        assertEquals(0, elevationTriggeredCount)
        assertFalse(server.state.value.isTransportElevating)
        assertTrue(server.state.value.isBluetoothFallbackActive)
        assertNull(server.state.value.selectedPeerHost)

        // Heavy file transfer / streaming explicitly triggers Wi-Fi elevation
        server.switchSlowBtTransferToWifi()
        assertEquals(1, elevationTriggeredCount)
        assertTrue(server.state.value.isTransportElevating)
    }

    @Test
    fun `offline FileExplorer never falls back to 127_0_0_1 and returns PeerOfflineException`() = runBlocking {
        server.onFileExplorerOpened(emptyList(), TransportHealthState())

        assertNull(server.state.value.selectedPeerHost)
        assertFalse(server.state.value.isTransportElevating)
        assertTrue(server.state.value.entries.isEmpty())
        assertEquals(
            PeerOfflineException.DEFAULT_MESSAGE,
            server.state.value.statusNote
        )

        val endpointResult = server.requireConnectedPeerEndpoint(emptyList())
        assertTrue(endpointResult.isFailure)
        assertTrue(endpointResult.exceptionOrNull() is PeerOfflineException)

        val browseResult = server.fetchRemoteDirectory(peerHost = null, peerPort = server.getListeningPort())
        assertTrue(browseResult.isFailure)
        assertTrue(browseResult.exceptionOrNull() is PeerOfflineException)
        assertEquals(
            PeerOfflineException.DEFAULT_MESSAGE,
            server.state.value.statusNote
        )
    }

    @Test
    fun `bluetooth directory listing and small file transfer handle 5MB limit accurately`() {
        val smallFile = File(tempRoot, "small_doc.txt").apply {
            writeBytes(ByteArray(1024) { 0x41 })
        }
        val oversizedFile = File(tempRoot, "large_movie.bin").apply {
            writeBytes(ByteArray((RemoteFileAndStreamServer.MAX_BT_SMALL_FILE_BYTES + 128L).toInt()))
        }

        val listing = server.buildLocalDirectoryListing("")
        assertEquals(2, listing.entries.size)
        server.onBtDirectoryListingReceived(listing)
        assertTrue(server.state.value.isBluetoothFallbackActive)
        assertEquals(2, server.state.value.entries.size)

        val sentPackets = mutableListOf<ControlPacket.BtSmallFileTransferPacket>()
        val smallRes = server.sendSmallFileOverBluetooth(smallFile, "Uploads") { pkt ->
            if (pkt is ControlPacket.BtSmallFileTransferPacket) sentPackets.add(pkt)
            true
        }
        assertTrue(smallRes.isSuccess)
        assertEquals(1, sentPackets.size)
        assertEquals("small_doc.txt", sentPackets.first().fileName)

        val bigRes = server.sendSmallFileOverBluetooth(oversizedFile, "Uploads") { true }
        assertTrue(bigRes.isFailure)
    }

    @Test
    fun `bluetooth file transfer across two devices with distinct session tokens preserves exact bytes`(): Unit = runBlocking {
        val originalBytes = ByteArray(72_500) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val sourceFile = File(tempRoot, "cross_device_photo.jpg").apply {
            writeBytes(originalBytes)
        }
        val senderServer = RemoteFileAndStreamServer(
            context = context,
            storageRootProvider = { tempRoot },
            sessionTokenProvider = { "device-A-local-token" }
        )
        val receiverServer = RemoteFileAndStreamServer(
            context = context,
            storageRootProvider = { tempRoot },
            sessionTokenProvider = { "device-B-completely-different-token" }
        )
        try {
            val captured = mutableListOf<ControlPacket.BtSmallFileTransferPacket>()
            val sendRes = senderServer.sendSmallFileOverBluetooth(sourceFile, "") { pkt ->
                if (pkt is ControlPacket.BtSmallFileTransferPacket) captured.add(pkt)
                true
            }
            assertTrue(sendRes.isSuccess)
            assertTrue(captured.size >= 3)

            captured.forEach { chunk ->
                receiverServer.handleIncomingBtSmallFilePacket(chunk) { true }
            }
            // Wait briefly for receiver's IO coroutine to flush the file
            var savedPath: String? = null
            repeat(30) {
                savedPath = receiverServer.state.value.lastDownloadedFilePath
                if (savedPath != null) return@repeat
                kotlinx.coroutines.delay(50L)
            }
            assertTrue("Expected receiver to save file", !savedPath.isNullOrBlank())
            val savedFile = File(savedPath!!)
            assertTrue(savedFile.exists())
            assertArrayEquals(originalBytes, savedFile.readBytes())
            savedFile.delete()
        } finally {
            senderServer.destroy()
            receiverServer.destroy()
        }
    }

    @Test
    fun `thumbnail endpoint builds cached webp preview for images and rejects text files`() {
        val sampleImg = File(tempRoot, "preview.png")
        val bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        sampleImg.outputStream().use { out ->
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        File(tempRoot, "notes.txt").writeText("hello")

        val port = server.getListeningPort()
        val thumbUrl = server.buildThumbnailUrl("127.0.0.1", port, "preview.png")
        val imgConn = (URL(thumbUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-Bridge-Token", TEST_SESSION_TOKEN)
        }
        try {
            assertEquals(HttpURLConnection.HTTP_OK, imgConn.responseCode)
            assertEquals("image/webp", imgConn.contentType?.substringBefore(';'))
            val bytes = imgConn.inputStream.use { it.readBytes() }
            assertTrue(bytes.isNotEmpty())
        } finally {
            imgConn.disconnect()
        }

        val txtThumbUrl = server.buildThumbnailUrl("127.0.0.1", port, "notes.txt")
        val txtConn = (URL(txtThumbUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-Bridge-Token", TEST_SESSION_TOKEN)
        }
        try {
            assertEquals(HttpURLConnection.HTTP_BAD_REQUEST, txtConn.responseCode)
        } finally {
            txtConn.disconnect()
        }
    }

    @Test
    fun `OfflineFileTransferQueue auto-renames duplicate filenames and cleans staged files on COMPLETED`() {
        val queue = OfflineFileTransferQueue(context)
        val sourceFile = File(tempRoot, "lecture.pdf").apply {
            writeBytes("PDF-LECTURE-CONTENT".toByteArray())
        }
        val sourceUri = Uri.fromFile(sourceFile)
        val peerId = "peer-rename-test-${System.nanoTime()}"

        val first = queue.stageOutgoingUriForPeer(peerId, "Peer A", sourceUri)
        val second = queue.stageOutgoingUriForPeer(peerId, "Peer A", sourceUri)

        assertTrue(first != null)
        assertTrue(second != null)
        val firstStaged = File(first!!.localStagedOrSavedPath)
        val secondStaged = File(second!!.localStagedOrSavedPath)

        assertEquals("lecture.pdf", firstStaged.name)
        assertEquals("lecture (1).pdf", secondStaged.name)
        assertTrue(firstStaged.exists())
        assertTrue(secondStaged.exists())

        queue.updateTransferProgress(
            transferId = first.transferId,
            bytesTransferred = first.totalBytes,
            status = QueuedTransferStatus.COMPLETED
        )
        assertFalse("Staged file should be deleted when marked COMPLETED", firstStaged.exists())
        assertTrue("Second staged file should remain until completed", secondStaged.exists())

        queue.updateTransferProgress(
            transferId = second.transferId,
            bytesTransferred = second.totalBytes,
            status = QueuedTransferStatus.COMPLETED
        )
        assertFalse(secondStaged.exists())
    }

    @Test
    fun `POST dropbox upload stores receive-only submission and rejects unauthenticated requests`() {
        val port = server.getListeningPort()
        val sessionId = "seminar_${System.nanoTime()}"
        val payload = "Homework submission payload 12345".toByteArray()

        // 1. Unauthenticated request without token or QuickDrop key must be rejected (403)
        val unauthConn = (URL("http://127.0.0.1:$port/dropbox/upload?sessionId=$sessionId&filename=hw.txt")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
            outputStream.use { it.write(payload) }
        }
        try {
            assertEquals(HttpURLConnection.HTTP_FORBIDDEN, unauthConn.responseCode)
        } finally {
            unauthConn.disconnect()
        }

        // 2. Authenticated receive-only upload via X-QuickDrop-Key succeeds and saves to group_dropbox
        val authConn = (URL("http://127.0.0.1:$port/dropbox/upload?sessionId=$sessionId&filename=hw.txt")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("X-QuickDrop-Key", "123456")
            setFixedLengthStreamingMode(payload.size)
            outputStream.use { it.write(payload) }
        }
        try {
            assertEquals(HttpURLConnection.HTTP_OK, authConn.responseCode)
            val responseBody = authConn.inputStream.use { it.readBytes().decodeToString() }
            assertTrue(responseBody.contains("\"status\":\"ok\""))
            assertTrue(responseBody.contains("hw.txt"))
        } finally {
            authConn.disconnect()
        }

        val savedDropboxFile = File(context.filesDir, "group_dropbox/$sessionId/hw.txt")
        assertTrue(savedDropboxFile.exists())
        assertArrayEquals(payload, savedDropboxFile.readBytes())

        // 3. Receive-only verification: QuickDrop key cannot list /api/list
        val listConn = (URL("http://127.0.0.1:$port/api/list")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-QuickDrop-Key", "123456")
        }
        try {
            assertEquals(HttpURLConnection.HTTP_FORBIDDEN, listConn.responseCode)
        } finally {
            listConn.disconnect()
            File(context.filesDir, "group_dropbox/$sessionId").deleteRecursively()
        }
    }

    @Test
    fun `Quick Drop query key authenticates over LAN HTTP portal without Secure cookie flag and emits Secure only on TLS`() {
        val dropCookieHttp = com.omni.bridge.files.AuthenticatedNanoHttpServer.buildDropCookieHeader(
            token = "654321",
            isTlsActive = false
        )
        assertTrue(dropCookieHttp.contains("sb_drop_key=654321"))
        assertTrue(dropCookieHttp.contains("HttpOnly"))
        assertFalse("Plain LAN HTTP cookie must omit Secure attribute so Safari/iOS sends it", dropCookieHttp.contains("; Secure"))

        val dropCookieHttps = com.omni.bridge.files.AuthenticatedNanoHttpServer.buildDropCookieHeader(
            token = "654321",
            isTlsActive = true
        )
        assertTrue("HTTPS cookie must enforce Secure attribute", dropCookieHttps.contains("; Secure"))

        // Enable companion LAN HTTP compatibility portal and verify ?key= query authentication
        server.setLanHttpPortalEnabled(true)
        val httpPort = server.getHttpCompatibilityPort() ?: -1
        assertTrue("Companion HTTP portal must bind a valid port", httpPort > 0)
        val httpUrl = server.state.value.webDropHttpUrl.orEmpty()
        assertTrue("Expected http:// LAN portal URL, got $httpUrl", httpUrl.startsWith("http://127.0.0.1:$httpPort/drop"))

        val dropConn = (URL("http://127.0.0.1:$httpPort/drop?key=123456").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
        }
        try {
            assertEquals(HttpURLConnection.HTTP_OK, dropConn.responseCode)
            val setCookie = dropConn.getHeaderField("Set-Cookie").orEmpty()
            assertTrue("Expected Set-Cookie for authenticated /drop?key= load", setCookie.contains("sb_drop_key=123456"))
            assertFalse("Plain HTTP /drop must not mark cookie Secure", setCookie.contains("; Secure"))
        } finally {
            dropConn.disconnect()
            server.setLanHttpPortalEnabled(false)
        }
    }

    @Test
    fun `TinkEncryptedPrefs getAll decrypts every stored entry with its key-bound AAD`() {
        val prefsName = "tink_getall_test_${System.nanoTime()}"
        val prefs = com.omni.bridge.security.TinkEncryptedPrefs(
            context = context,
            prefsName = prefsName
        )
        prefs.edit()
            .putString("token_a", "alpha-secret")
            .putInt("port_num", 8443)
            .putBoolean("lan_http", true)
            .commit()

        val all = prefs.all
        assertEquals("alpha-secret", all["token_a"])
        assertEquals(8443, all["port_num"])
        assertEquals(true, all["lan_http"])
        assertFalse("Internal key index must not leak into getAll()", all.keys.any { it.contains("key_index") })

        prefs.edit().remove("port_num").commit()
        val afterRemove = prefs.all
        assertEquals(2, afterRemove.size)
        assertNull(afterRemove["port_num"])
        assertEquals("alpha-secret", afterRemove["token_a"])
    }

    @Test
    fun `RemoteMailRelay configureHostnameVerification enforces HTTPS endpoint identification`() {
        val relay = com.omni.bridge.network.RemoteMailRelay(context)
        val sslFactory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
        val socket = sslFactory.createSocket() as javax.net.ssl.SSLSocket
        try {
            relay.configureHostnameVerification(socket)
            assertEquals("HTTPS", socket.sslParameters.endpointIdentificationAlgorithm)
        } finally {
            runCatching { socket.close() }
        }
    }
}
