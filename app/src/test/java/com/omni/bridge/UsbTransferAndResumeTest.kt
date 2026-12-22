package com.omni.bridge

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import com.omni.bridge.usb.InsufficientStorageException
import com.omni.bridge.usb.Usb20GbTransferEngine
import com.omni.bridge.usb.UsbOneSecondSpeedMonitor
import com.omni.bridge.usb.UsbTransferCoordinator
import com.omni.bridge.usb.WiredUsbLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.RandomAccessFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbTransferAndResumeTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "usb_transfer_test_${System.nanoTime()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test(expected = InsufficientStorageException::class)
    fun `verifyAvailableStorage throws InsufficientStorageException when requiredBytes exceeds StatFs free space`() {
        val engine = Usb20GbTransferEngine()
        engine.verifyAvailableStorage(tempDir, Long.MAX_VALUE)
    }

    @Test
    fun `computeBlockCheckpoints and verifyResumeOffset detect corrupted tail and resume from verified block`() {
        val engine = Usb20GbTransferEngine()
        val blockSize = 64L * 1024L // 64 KB blocks for fast deterministic test
        val sourceFile = File(tempDir, "checkpoint_src.bin").apply {
            writeBytes(ByteArray((blockSize * 3 + 12_345).toInt()) { ((it * 17 + 5) and 0xFF).toByte() })
        }
        val partialDest = File(tempDir, "checkpoint_dest.bin.syncpart").apply {
            writeBytes(sourceFile.readBytes())
        }

        val checkpoints = RandomAccessFile(sourceFile, "r").use { raf ->
            engine.computeBlockCheckpoints(raf.channel, sourceFile.length(), blockSize = blockSize)
        }
        assertEquals(4, checkpoints.size)

        // Corrupt a byte inside block 2 (offset = 2 * blockSize + 100)
        RandomAccessFile(partialDest, "rw").use { raf ->
            raf.seek(blockSize * 2 + 100)
            raf.write(0xFF xor raf.read())
        }

        val resumeOffset = RandomAccessFile(partialDest, "r").use { raf ->
            engine.verifyResumeOffset(raf.channel, checkpoints)
        }
        assertEquals(blockSize * 2, resumeOffset)
    }

    @Test
    fun `Usb20GbTransferEngine LinkSeal AES-256-GCM round-trip and mid-transfer resume over mock WiredUsbLink`() = runBlocking {
        val engine = Usb20GbTransferEngine(chunkSizeBytes = Usb20GbTransferEngine.MIN_CHUNK_BYTES)
        val totalSize = (2 * 1024 * 1024) + 123_456 // ~2.12 MB (3 chunks of 1 MB, 1 MB, 123 KB)
        val sourceBytes = ByteArray(totalSize) { idx -> ((idx * 29 + 11) and 0xFF).toByte() }
        val sourceFile = File(tempDir, "large_backup.iso").apply {
            writeBytes(sourceBytes)
        }
        val destDir = File(tempDir, "dest").apply { mkdirs() }

        val masterKey = ByteArray(32) { (it + 1).toByte() }
        val sessionSalt = "usb-test-salt-v1".toByteArray()
        val senderSeal = LinkSeal(masterKey, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.AES_256_GCM)
        val receiverSeal = LinkSeal(masterKey, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.AES_256_GCM)

        // Phase 1: Simulate mid-transfer disconnect after 1 chunk (1 MB)
        val phase1Queue = ArrayBlockingQueue<ByteArray>(16)
        val phase1Link = object : WiredUsbLink {
            private var writes = 0
            override fun writeChunk(buf: ByteArray, length: Int) {
                if (writes < 1) {
                    phase1Queue.put(buf.copyOf(length))
                }
                writes++
            }
            override fun readChunk(buf: ByteArray): Int {
                val frame = phase1Queue.poll() ?: return -1
                System.arraycopy(frame, 0, buf, 0, frame.size)
                return frame.size
            }
            override fun close() {}
        }

        val sendPhase1 = engine.sendFileOverUsbLink(
            link = phase1Link,
            sourceFile = sourceFile,
            sessionId = "usb-sess-1",
            linkSeal = senderSeal,
            scope = this
        )
        assertEquals(totalSize.toLong(), sendPhase1.bytesTransferred)

        val recvPhase1 = engine.receiveFileOverUsbLink(
            context = context,
            link = phase1Link,
            sessionId = "usb-sess-1",
            fileName = "large_backup.iso",
            totalBytes = totalSize.toLong(),
            linkSeal = receiverSeal,
            scope = this,
            fallbackDir = destDir
        )
        assertEquals(Usb20GbTransferEngine.MIN_CHUNK_BYTES.toLong(), recvPhase1.bytesTransferred)
        val syncPartFile = File(destDir, "large_backup.iso.syncpart")
        assertTrue("Incomplete transfer must preserve .syncpart for resume", syncPartFile.exists())
        assertFalse("Incomplete transfer must not finalize destination file", File(destDir, "large_backup.iso").exists())

        // Phase 2: Compute 1 MB checkpoint on existing .syncpart and resume from offset = 1 MB
        val phase1Checkpoints = RandomAccessFile(sourceFile, "r").use { raf ->
            engine.computeBlockCheckpoints(raf.channel, totalSize.toLong(), blockSize = Usb20GbTransferEngine.MIN_CHUNK_BYTES.toLong())
        }
        val senderSeal2 = LinkSeal(masterKey, LinkRole.INITIATOR, sessionSalt, LinkCipherSuite.AES_256_GCM)
        val receiverSeal2 = LinkSeal(masterKey, LinkRole.RESPONDER, sessionSalt, LinkCipherSuite.AES_256_GCM)

        val phase2Queue = ArrayBlockingQueue<ByteArray>(16)
        val phase2Link = object : WiredUsbLink {
            override fun writeChunk(buf: ByteArray, length: Int) {
                phase2Queue.put(buf.copyOf(length))
            }
            override fun readChunk(buf: ByteArray): Int {
                val frame = phase2Queue.poll() ?: return -1
                System.arraycopy(frame, 0, buf, 0, frame.size)
                return frame.size
            }
            override fun close() {}
        }

        val sendPhase2 = engine.sendFileOverUsbLink(
            link = phase2Link,
            sourceFile = sourceFile,
            sessionId = "usb-sess-2",
            linkSeal = senderSeal2,
            scope = this,
            startOffset = Usb20GbTransferEngine.MIN_CHUNK_BYTES.toLong()
        )
        assertEquals(Usb20GbTransferEngine.MIN_CHUNK_BYTES.toLong(), sendPhase2.resumedFromOffset)

        val recvPhase2 = engine.receiveFileOverUsbLink(
            context = context,
            link = phase2Link,
            sessionId = "usb-sess-2",
            fileName = "large_backup.iso",
            totalBytes = totalSize.toLong(),
            linkSeal = receiverSeal2,
            scope = this,
            checkpoints = phase1Checkpoints,
            fallbackDir = destDir
        )

        assertEquals(Usb20GbTransferEngine.MIN_CHUNK_BYTES.toLong(), recvPhase2.resumedFromOffset)
        assertEquals(totalSize.toLong(), recvPhase2.bytesTransferred)
        val finalFile = File(destDir, "large_backup.iso")
        assertTrue("Completed transfer must finalize destination file", finalFile.exists())
        assertArrayEquals(sourceBytes, finalFile.readBytes())
    }

    @Test
    fun `sealChunkAes256Gcm and openChunkAes256Gcm round-trip raw chunk with AAD`() {
        val engine = Usb20GbTransferEngine()
        val key = ByteArray(32) { (it * 3 + 1).toByte() }
        val nonce = ByteArray(12) { (it + 10).toByte() }
        val aad = "offset:4096".toByteArray()
        val plain = "Bridge USB 20GB AES-GCM payload".toByteArray()

        val sealed = engine.sealChunkAes256Gcm(key, nonce, plain, aad)
        val opened = engine.openChunkAes256Gcm(key, nonce, sealed, aad)
        assertArrayEquals(plain, opened)
    }

    @Test
    fun `UsbOneSecondSpeedMonitor computes instant, average MBps and ETA accurately`() {
        val clockMs = AtomicLong(10_000L)
        val totalBytes = 100_000_000L // 100 MB
        val monitor = UsbOneSecondSpeedMonitor(
            sessionId = "sess-speed-1",
            fileName = "movie_4k.mkv",
            linkMode = "USB_AOA",
            totalBytes = totalBytes,
            timeProviderMs = { clockMs.get() }
        )

        // Start at t=10_000ms with 0 bytes
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val job = monitor.start(scope, initialBytes = 0L)
        job.cancel() // drive sampling deterministically without background delay

        // Advance 1,000 ms and record 25,000,000 bytes (25 MB/s)
        clockMs.addAndGet(1_000L)
        monitor.recordBytes(25_000_000L)
        val snap1 = monitor.sampleNow()

        assertEquals("sess-speed-1", snap1.sessionId)
        assertEquals("movie_4k.mkv", snap1.fileName)
        assertEquals(25.0, snap1.instantMbPerSec, 0.01)
        assertEquals(25.0, snap1.averageMbPerSec, 0.01)
        assertEquals(25_000_000L, snap1.bytesTransferred)
        assertEquals(3L, snap1.etaSeconds) // 75 MB remaining / 25 MB/s = 3s

        // Advance another 1,000 ms and record 75,000,000 bytes (75 MB/s instant, 50 MB/s avg)
        clockMs.addAndGet(1_000L)
        monitor.recordBytes(75_000_000L)
        val snap2 = monitor.sampleNow()

        assertEquals(75.0, snap2.instantMbPerSec, 0.01)
        assertEquals(50.0, snap2.averageMbPerSec, 0.01)
        assertEquals(100_000_000L, snap2.bytesTransferred)
        assertEquals(0L, snap2.etaSeconds)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `UsbTransferCoordinator refreshRole clears charge-only error when data cable recovers`() = runBlocking {
        val usbChargeOnly = Intent("android.hardware.usb.action.USB_STATE").apply {
            putExtra("connected", true)
            putExtra("configured", false)
        }
        context.sendStickyBroadcast(usbChargeOnly)

        val coordinator = UsbTransferCoordinator(context)
        try {
            coordinator.refreshRole()
            val chargeOnlyState = withTimeout(5_000L) {
                coordinator.state.first { it.isChargeOnlyCable }
            }
            assertEquals("Charge-only cable detected", chargeOnlyState.errorMessage)

            val usbDataConfigured = Intent("android.hardware.usb.action.USB_STATE").apply {
                putExtra("connected", true)
                putExtra("configured", true)
            }
            context.sendStickyBroadcast(usbDataConfigured)

            coordinator.refreshRole()
            val recoveredState = withTimeout(5_000L) {
                coordinator.state.first { !it.isChargeOnlyCable }
            }
            assertNull(recoveredState.errorMessage)
            context.removeStickyBroadcast(usbDataConfigured)
        } finally {
            context.removeStickyBroadcast(usbChargeOnly)
            coordinator.cancelActive()
        }
    }
}
