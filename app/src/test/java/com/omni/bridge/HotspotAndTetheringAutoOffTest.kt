package com.omni.bridge

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.network.InternetShareProxyServer
import com.omni.bridge.network.TetheringAutoOffWatchdog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HotspotAndTetheringAutoOffTest {

    @Test
    fun `readHttpHeaderBytes parses CONNECT header without consuming subsequent TLS ClientHello bytes`() {
        val connectHeader = (
            "CONNECT example.com:443 HTTP/1.1\r\n" +
                "Host: example.com:443\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)

        // Synthetic TLS 1.2/1.3 ClientHello record header + payload immediately following \r\n\r\n
        val tlsClientHello = byteArrayOf(
            0x16, 0x03, 0x01, 0x00, 0x05,
            0x01, 0x00, 0x00, 0x01, 0x00
        )

        val streamBytes = connectHeader + tlsClientHello
        val input = ByteArrayInputStream(streamBytes)

        val parsedHeaderBytes = InternetShareProxyServer.readHttpHeaderBytes(input)
        assertNotNull(parsedHeaderBytes)
        val nonNullHeader = requireNotNull(parsedHeaderBytes)
        assertArrayEquals(connectHeader, nonNullHeader)

        val headerText = nonNullHeader.toString(StandardCharsets.ISO_8859_1)
        assertTrue(headerText.startsWith("CONNECT example.com:443 HTTP/1.1\r\n"))
        assertTrue(headerText.endsWith("\r\n\r\n"))

        // Critical: no BufferedReader over-read — all TLS ClientHello bytes must still be unread in the stream
        val remainingBytes = input.readBytes()
        assertArrayEquals(tlsClientHello, remainingBytes)
    }

    @Test
    fun `isBlockedResolvedAddress blocks loopback private CGNAT link-local IPv6 ULA and IPv4-mapped IPv6 while allowing public IPs`() {
        val blockedIps = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "::1",
            "fc00::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1"
        )

        for (ip in blockedIps) {
            val addr = InetAddress.getByName(ip)
            assertTrue(
                "Expected SSRF validator to block $ip",
                InternetShareProxyServer.isBlockedResolvedAddress(addr)
            )
        }

        // Explicitly construct raw 16-byte IPv4-mapped IPv6 InetAddress instances in case JVM normalizes getByName
        val mappedLoopback = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)
        )
        val mappedPrivate = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -64, -88, 1, 1)
        )
        assertTrue(
            "Expected SSRF validator to block raw ::ffff:127.0.0.1",
            InternetShareProxyServer.isBlockedResolvedAddress(mappedLoopback)
        )
        assertTrue(
            "Expected SSRF validator to block raw ::ffff:192.168.1.1",
            InternetShareProxyServer.isBlockedResolvedAddress(mappedPrivate)
        )

        val publicIpv4 = InetAddress.getByName("93.184.216.34")
        assertFalse(
            "Expected SSRF validator to allow public IP 93.184.216.34",
            InternetShareProxyServer.isBlockedResolvedAddress(publicIpv4)
        )
    }

    @Test
    fun `HotspotWakeController onUnavailable clears bound state and updates statusNote`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val shadowCm = shadowOf(cm)

        val controller = HotspotWakeController(ctx) { _, _ -> }
        controller.joinRemoteHotspot(
            ssid = "Bridge-Host",
            passphrase = "secret-passphrase",
            targetIp = "192.168.43.1",
            preferredBand = HotspotBand.BAND_5GHZ
        )

        val callbacks = shadowCm.networkCallbacks
        assertTrue("Expected NetworkCallback to be registered", callbacks.isNotEmpty())

        callbacks.forEach { it.onUnavailable() }

        val state = controller.state.value
        assertFalse(state.isClientBoundToRemoteHotspot)
        assertTrue(state.statusNote.contains("unavailable", ignoreCase = true))
    }

    @Test
    fun `TetheringAutoOffWatchdog does not fire while activeStreams gt 0 and fires when idle or triggered`() = runTest {
        var fireCount = 0
        val watchdog = TetheringAutoOffWatchdog(
            idleTimeoutMs = 5_000L,
            checkIntervalMs = 1_000L,
            scope = this,
            clockMs = { testScheduler.currentTime },
            onAutoOff = { fireCount++ }
        )
        watchdog.start()

        watchdog.onStreamOpened()
        assertEquals(1, watchdog.activeStreams.get())

        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals("Watchdog must not fire while activeStreams > 0", 0, fireCount)

        watchdog.onStreamClosed()
        assertEquals(0, watchdog.activeStreams.get())

        // Before idleTimeoutMs elapses, should not have fired yet
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(0, fireCount)

        // Once idleTimeoutMs elapses with activeStreams == 0, it fires
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals("Watchdog should fire after idleTimeoutMs when activeStreams == 0", 1, fireCount)

        // Restarting resets the one-shot trigger; triggerNow(reason) fires immediately and is idempotent
        watchdog.start()
        watchdog.triggerNow("manual_stop")
        runCurrent()
        assertEquals(2, fireCount)

        watchdog.triggerNow("duplicate_stop")
        runCurrent()
        assertEquals(2, fireCount)
    }
}
