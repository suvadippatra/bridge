package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.audio.CallAudioRelayEngine
import com.omni.bridge.audio.OpusOrAdpcmAudioCodec
import com.omni.bridge.cast.AimdCastBitrateController
import com.omni.bridge.files.RemotePreviewCacheManager
import com.omni.bridge.security.ResourceTokenSealer
import com.omni.bridge.security.SealedResourceType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveCacheCodecAndRelayTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `ResourceTokenSealer strict HKDF mode fails closed on blank secret and round-trips with valid secret`() {
        val now = 1_760_000_000_000L
        assertNull(ResourceTokenSealer.resolveStrictKeyOrNull(null))
        assertNull(ResourceTokenSealer.resolveStrictKeyOrNull("   "))
        assertNull(
            ResourceTokenSealer.sealResourceStrict(
                type = SealedResourceType.FILE,
                targetPathOrUri = "/storage/emulated/0/Documents/spec.pdf",
                sessionSecret = "   ",
                nowMs = now
            )
        )

        val secret = "session-token-hkdf-strict-2026-alpha"
        val sealed = ResourceTokenSealer.sealResourceStrict(
            type = SealedResourceType.FILE,
            targetPathOrUri = "/storage/emulated/0/Documents/spec.pdf",
            mimeType = "application/pdf",
            peerDeviceId = "peer-tablet-1",
            sessionSecret = secret,
            ttlMs = 60_000L,
            nowMs = now
        )
        assertNotNull(sealed)

        // Blank secret fails closed on open
        assertNull(
            ResourceTokenSealer.openResourceStrict(
                sealedToken = sealed!!,
                sessionSecret = "",
                nowMs = now + 1_000L
            )
        )
        // Wrong secret fails closed
        assertNull(
            ResourceTokenSealer.openResourceStrict(
                sealedToken = sealed,
                sessionSecret = "wrong-session-token",
                nowMs = now + 1_000L
            )
        )
        // Wrong peer fails closed
        assertNull(
            ResourceTokenSealer.openResourceStrict(
                sealedToken = sealed,
                sessionSecret = secret,
                expectedPeerId = "peer-attacker",
                nowMs = now + 1_000L
            )
        )
        // Expired token fails closed
        assertNull(
            ResourceTokenSealer.openResourceStrict(
                sealedToken = sealed,
                sessionSecret = secret,
                expectedPeerId = "peer-tablet-1",
                nowMs = now + 120_000L
            )
        )
        // Valid secret, peer, and timestamp succeeds
        val opened = ResourceTokenSealer.openResourceStrict(
            sealedToken = sealed,
            sessionSecret = secret,
            expectedPeerId = "peer-tablet-1",
            nowMs = now + 10_000L
        )
        assertNotNull(opened)
        assertEquals(SealedResourceType.FILE, opened!!.type)
        assertEquals("/storage/emulated/0/Documents/spec.pdf", opened.targetPathOrUri)
        assertEquals("application/pdf", opened.mimeType)
    }

    @Test
    fun `RemotePreviewCacheManager classifies live viewer types and manages cache lifecycle`() = runBlocking {
        val cacheManager = RemotePreviewCacheManager(context, maxCacheBytes = 512L)
        cacheManager.clearAllCache()

        val imageEntry = RemoteFileEntry(
            name = "sunset.jpg",
            path = "/sdcard/DCIM/sunset.jpg",
            isDirectory = false,
            sizeBytes = 256L,
            lastModified = 1_000L,
            mimeType = "image/jpeg"
        )
        val pdfEntry = RemoteFileEntry(
            name = "notes.pdf",
            path = "/sdcard/Documents/notes.pdf",
            isDirectory = false,
            sizeBytes = 256L,
            lastModified = 2_000L,
            mimeType = "application/pdf"
        )
        val codeEntry = RemoteFileEntry(
            name = "Main.kt",
            path = "/sdcard/Code/Main.kt",
            isDirectory = false,
            sizeBytes = 128L,
            lastModified = 3_000L,
            mimeType = "application/octet-stream"
        )
        val videoEntry = RemoteFileEntry(
            name = "clip.mp4",
            path = "/sdcard/Movies/clip.mp4",
            isDirectory = false,
            sizeBytes = 4096L,
            lastModified = 4_000L,
            mimeType = "video/mp4"
        )
        val dirEntry = RemoteFileEntry(
            name = "DCIM",
            path = "/sdcard/DCIM",
            isDirectory = true,
            sizeBytes = 0L,
            lastModified = 5_000L,
            mimeType = ""
        )

        assertTrue(RemotePreviewCacheManager.isImageEntry(imageEntry))
        assertFalse(RemotePreviewCacheManager.isImageEntry(dirEntry))
        assertTrue(RemotePreviewCacheManager.isPdfEntry(pdfEntry))
        assertTrue(RemotePreviewCacheManager.isTextOrCodeEntry(codeEntry))
        assertTrue(RemotePreviewCacheManager.isMediaStreamEntry(videoEntry))

        // Populate private cache directory and verify cache hit + stats + clearAllCache
        val cacheDir = File(context.cacheDir, RemotePreviewCacheManager.CACHE_DIR_NAME).apply { mkdirs() }
        val key = cacheManager.buildCacheKey("peer-1", imageEntry)
        val cachedFile = File(cacheDir, key)
        cachedFile.writeBytes(ByteArray(256) { 0x42 })

        val hit = cacheManager.getCachedFileIfPresent("peer-1", imageEntry)
        assertNotNull(hit)
        assertEquals(cachedFile.absolutePath, hit!!.absolutePath)
        assertEquals(1, cacheManager.cachedFileCount())
        assertEquals(256L, cacheManager.cacheSizeBytes())

        // Save cached file straight to Downloads with zero network transfer
        val savedResult = cacheManager.saveCachedFileToDownloads(hit, "sunset.jpg")
        assertTrue(savedResult.isSuccess)
        val savedFile = savedResult.getOrThrow()
        assertTrue(savedFile.exists())
        assertEquals(256L, savedFile.length())
        savedFile.delete()

        val freed = cacheManager.clearAllCache()
        assertEquals(256L, freed)
        assertEquals(0, cacheManager.cachedFileCount())
        assertEquals(0L, cacheManager.cacheSizeBytes())
    }

    @Test
    fun `RemotePreviewCacheManager initializes Media3 SimpleCache and reports clearable cache metrics`() = runBlocking {
        RemotePreviewCacheManager.releaseMediaSimpleCacheForTests()
        val cacheManager = RemotePreviewCacheManager(context)
        try {
            val simpleCache = RemotePreviewCacheManager.getOrCreateMediaSimpleCache(context)
            assertNotNull(simpleCache)
            val cacheDir = File(context.cacheDir, RemotePreviewCacheManager.MEDIA_CACHE_DIR_NAME)
            assertTrue(cacheDir.exists())
            assertTrue(simpleCache!!.cacheSpace >= 0L)
            assertEquals(simpleCache.cacheSpace, RemotePreviewCacheManager.mediaCacheSizeBytes(context))

            val exportResult = cacheManager.exportCachedMediaStreamToDownloads(
                "https://192.168.1.50:45457/api/stream?token=missing",
                "clip.mp4"
            )
            assertTrue(exportResult.isSuccess)
            assertNull(exportResult.getOrNull())

            RemotePreviewCacheManager.clearMediaSimpleCache(context)
            assertEquals(0L, RemotePreviewCacheManager.mediaCacheSizeBytes(context))
        } finally {
            RemotePreviewCacheManager.releaseMediaSimpleCacheForTests()
        }
    }

    @Test
    fun `OpusOrAdpcmAudioCodec compresses 16kHz PCM with ADPCM fallback and round-trips`() {
        val codec = OpusOrAdpcmAudioCodec(
            sampleRateHz = 16_000,
            channelCount = 1,
            opusBitrateBps = 32_000,
            preferOpus = false // deterministic 4:1 ADPCM path on JVM
        )
        try {
            assertEquals(OpusOrAdpcmAudioCodec.ActiveCodec.ADPCM, codec.startEncoder())
            assertEquals(OpusOrAdpcmAudioCodec.ActiveCodec.ADPCM, codec.startDecoder())

            // 40 ms of 16 kHz mono PCM16 (640 samples = 1280 bytes)
            val sampleCount = 640
            val pcm = ByteArray(sampleCount * 2)
            for (i in 0 until sampleCount) {
                val s = (sin(2.0 * PI * 440.0 * i / 16_000.0) * 10_000.0).toInt().toShort()
                pcm[i * 2] = (s.toInt() and 0xFF).toByte()
                pcm[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
            }

            val wire = codec.encodeFrame(pcm)
            assertTrue(OpusOrAdpcmAudioCodec.isCompressedWireFrame(wire))
            assertEquals(OpusOrAdpcmAudioCodec.WIRE_MAGIC, wire[0])
            assertEquals(OpusOrAdpcmAudioCodec.ActiveCodec.ADPCM.wireTag, wire[1])
            assertTrue("Expected ~4:1 compression, got ${wire.size}B", wire.size < pcm.size / 3)

            val decoded = codec.decodeFrame(wire)
            assertTrue("Decoded PCM should approximate input length", decoded.size >= pcm.size - 8)

            // Legacy raw PCM passthrough when magic byte absent
            val rawLegacy = byteArrayOf(0x10, 0x20, 0x30, 0x40)
            assertArrayEquals(rawLegacy, codec.decodeFrame(rawLegacy))
        } finally {
            codec.release()
        }
    }

    @Test
    fun `AimdCastBitrateController performs additive increase multiplicative decrease and stays bounded`() {
        val updates = mutableListOf<Int>()
        val aimd = AimdCastBitrateController(
            minBitrateBps = 1_200_000,
            maxBitrateBps = 12_000_000,
            initialBitrateBps = 5_000_000,
            onBitrateUpdated = { updates.add(it) }
        )

        assertEquals(5_000_000, aimd.currentBitrate())

        // Healthy link after 2s cooldown -> +350 kbps
        val afterInc = aimd.onTelemetrySample(rttMs = 18L, pendingQueueFrames = 1, droppedFramesSinceLast = 0, nowMs = 3_000L)
        assertEquals(5_350_000, afterInc)

        // Congestion (dropped frame) -> 0.65x multiplicative decrease
        val afterDec = aimd.onTelemetrySample(rttMs = 95L, pendingQueueFrames = 6, droppedFramesSinceLast = 2, nowMs = 4_000L)
        assertEquals(3_477_500, afterDec)

        // Repeated severe congestion floors cleanly at 1.2 Mbps
        var t = 5_000L
        repeat(10) {
            aimd.onTelemetrySample(rttMs = 150L, pendingQueueFrames = 9, droppedFramesSinceLast = 3, nowMs = t)
            t += 1_000L
        }
        assertEquals(1_200_000, aimd.currentBitrate())

        // Repeated healthy samples cap cleanly at 12 Mbps
        aimd.reset(11_800_000)
        val capped = aimd.onTelemetrySample(rttMs = 12L, pendingQueueFrames = 0, droppedFramesSinceLast = 0, nowMs = 3_000L)
        assertEquals(12_000_000, capped)
        assertTrue(updates.isNotEmpty())
    }

    @Test
    fun `CallAudioRelayEngine packs valid UDP header and Zero-Trust blocks GROUP_PEER relay packets`() {
        val adpcmPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val packed = CallAudioRelayEngine.packUdpFrame(seq = 42, fromHost = true, adpcm = adpcmPayload)
        assertEquals(7 + adpcmPayload.size, packed.size)
        val bb = ByteBuffer.wrap(packed).order(ByteOrder.BIG_ENDIAN)
        assertEquals(0xB7C4, bb.short.toInt() and 0xFFFF)
        assertEquals(42, bb.int)
        assertEquals(1.toByte(), bb.get())
        val extracted = packed.copyOfRange(7, packed.size)
        assertArrayEquals(adpcmPayload, extracted)

        val router = TransportRouter(context)
        val coordinator = TransportPacketCoordinator(
            context = context,
            router = router,
            peerMap = ConcurrentHashMap()
        )
        try {
            val relayCtrl = ControlPacket.CallAudioRelayControlPacket(
                enable = true,
                role = "COMPANION_REQUEST",
                activeMode = CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY
            )
            val relayFrame = ControlPacket.CallAudioRelayFramePacket(
                seq = 1,
                fromHost = false,
                sampleRateHz = 16_000,
                payloadBase64 = "AAAA"
            )
            assertFalse(coordinator.isPacketAllowedForTier(PeerTrustTier.GROUP_PEER, relayCtrl))
            assertFalse(coordinator.isPacketAllowedForTier(PeerTrustTier.GROUP_PEER, relayFrame))
            assertTrue(coordinator.isPacketAllowedForTier(PeerTrustTier.OWNER_TRUSTED, relayCtrl))
            assertTrue(coordinator.isPacketAllowedForTier(PeerTrustTier.OWNER_TRUSTED, relayFrame))
        } finally {
            coordinator.destroy()
            router.destroy()
        }
    }
}
