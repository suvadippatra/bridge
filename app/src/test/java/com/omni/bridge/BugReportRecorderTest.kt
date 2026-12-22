package com.omni.bridge

import com.omni.bridge.diagnostics.BugReportCategory
import com.omni.bridge.diagnostics.BugReportLevel
import com.omni.bridge.diagnostics.BugReportRecorder
import com.omni.bridge.diagnostics.BugReportRedactor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BugReportRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        BugReportRedactor.clearSensitiveTermsForTesting()
    }

    @Test
    fun `BugReportRedactor strips phone numbers, emails, tokens, secrets, PEM keys, and MAC mid-bytes`() {
        val raw = """
            Call from +1 555-234-5678 or 9876543210, contactName="Alice Doe", email=alice@example.com
            notify bob@example.org
            https://192.168.1.10:8766/#token=superSecretToken123&session=ok
            Bearer myAccessToken98765 password=topSecretValue
            peerMac=AA:BB:CC:DD:EE:FF hex=0123456789abcdef0123456789abcdef
            -----BEGIN PRIVATE KEY-----
            MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw
            -----END PRIVATE KEY-----
        """.trimIndent()

        val scrubbed = BugReportRedactor.redact(raw, maxLength = 2000)
        assertFalse(scrubbed.contains("555-234-5678"))
        assertFalse(scrubbed.contains("9876543210"))
        assertFalse(scrubbed.contains("Alice Doe"))
        assertFalse(scrubbed.contains("alice@example.com"))
        assertFalse(scrubbed.contains("bob@example.org"))
        assertFalse(scrubbed.contains("superSecretToken123"))
        assertFalse(scrubbed.contains("myAccessToken98765"))
        assertFalse(scrubbed.contains("topSecretValue"))
        assertFalse(scrubbed.contains("CC:DD:EE"))
        assertFalse(scrubbed.contains("0123456789abcdef0123456789abcdef"))
        assertFalse(scrubbed.contains("MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw"))
        assertTrue(scrubbed.contains("[PHONE]"))
        assertTrue(scrubbed.contains("[EMAIL]"))
        assertTrue(scrubbed.contains("[REDACTED]"))
        assertTrue(scrubbed.contains("AA:BB:**:**:**:FF"))
        assertTrue(scrubbed.contains("[SECRET_HEX]"))
        assertTrue(scrubbed.contains("[PRIVATE_KEY_REDACTED]"))
    }

    @Test
    fun `BugReportRedactor strips IPs, URLs, file paths, JWTs, Base64 secrets, OTPs, and dynamic peer terms`() {
        BugReportRedactor.registerSensitiveTerms(listOf("Pixel9Office", "DIRECT-XY-BridgeHub", "node-9988aabb"))

        val raw = """
            Connected Pixel9Office on DIRECT-XY-BridgeHub (node-9988aabb) at 192.168.49.1:45455 and fe80::1ff:fe23:4567:890a%wlan0
            OTP: 482910 pairing code 654321 ssid="HomeMesh5G" peerName="JohnPhone" fileName="TaxReturn2026.pdf"
            uri=content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsecret.pdf
            saved=/storage/emulated/0/Download/Bridge/PassportScan.jpg
            endpoint=https://10.0.0.25:8443/drop/session-abc
            jwt=eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c
            blob=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=
        """.trimIndent()

        val scrubbed = BugReportRedactor.redact(raw, maxLength = 2500)
        assertFalse(scrubbed.contains("Pixel9Office"))
        assertFalse(scrubbed.contains("DIRECT-XY-BridgeHub"))
        assertFalse(scrubbed.contains("node-9988aabb"))
        assertFalse(scrubbed.contains("192.168.49.1"))
        assertFalse(scrubbed.contains("fe80::1ff:fe23:4567:890a"))
        assertFalse(scrubbed.contains("482910"))
        assertFalse(scrubbed.contains("654321"))
        assertFalse(scrubbed.contains("HomeMesh5G"))
        assertFalse(scrubbed.contains("JohnPhone"))
        assertFalse(scrubbed.contains("TaxReturn2026.pdf"))
        assertFalse(scrubbed.contains("secret.pdf"))
        assertFalse(scrubbed.contains("PassportScan.jpg"))
        assertFalse(scrubbed.contains("10.0.0.25"))
        assertFalse(scrubbed.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"))
        assertFalse(scrubbed.contains("QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="))

        assertTrue(scrubbed.contains("[PRIVATE_VALUE]"))
        assertTrue(scrubbed.contains("[IP]"))
        assertTrue(scrubbed.contains("[IPv6]"))
        assertTrue(scrubbed.contains("[CODE]"))
        assertTrue(scrubbed.contains("[REDACTED]"))
        assertTrue(scrubbed.contains("[PATH]"))
        assertTrue(scrubbed.contains("[URL_REDACTED]"))
        assertTrue(scrubbed.contains("[JWT_REDACTED]"))
        assertTrue(scrubbed.contains("[SECRET_B64]"))
    }

    @Test
    fun `BugReportRedactor preserves generic words, word boundaries, and large USB telemetry counts while redacting real PII`() {
        BugReportRedactor.registerSensitiveTerms(
            listOf("Device", "Phone", "Tablet", "Hotspot", "Android", "123456", "John", "Pixel9Pro")
        )

        val raw = """
            Android Device Phone Tablet Hotspot connected to pixel9pro (version 123456)
            Johnson updated bytes=10737418240 total=21474836480 elapsedMs=12000000000 and 10737418240 bytes
            John called from 9876543210 tel=9123456789 callerNo=9988776655
        """.trimIndent()

        val scrubbed = BugReportRedactor.redact(raw, maxLength = 2000)
        assertTrue(scrubbed.contains("Android Device Phone Tablet Hotspot"))
        assertTrue(scrubbed.contains("version 123456"))
        assertTrue("Word boundary must protect Johnson", scrubbed.contains("Johnson updated"))
        assertTrue(scrubbed.contains("bytes=10737418240"))
        assertTrue(scrubbed.contains("total=21474836480"))
        assertTrue(scrubbed.contains("elapsedMs=12000000000"))
        assertTrue(scrubbed.contains("10737418240 bytes"))

        assertFalse("Case-insensitive peer name must be scrubbed", scrubbed.contains("pixel9pro"))
        assertFalse("Exact dynamic name John must be scrubbed", scrubbed.contains("John called"))
        assertFalse(scrubbed.contains("9876543210"))
        assertFalse(scrubbed.contains("9123456789"))
        assertFalse(scrubbed.contains("9988776655"))
        assertTrue(scrubbed.contains("[PHONE]"))
    }

    @Test
    fun `BugReportRedactor preserves hardware diagnostic codes and strips accidental PII in radio or OS errors`() {
        BugReportRedactor.registerSensitiveTerms(listOf("MyOfficePixel"))
        val raw = """
            Bluetooth control socket connected via BLE_L2CAP(psm=135,try=1) | bleRpa=false
            Wi-Fi Direct peer connect failed | code=2 desc=Wi-Fi Direct busy peer=MyOfficePixel ip=192.168.49.1 mac=AA:BB:CC:DD:EE:FF
            Call audio route updated | route=8 supported=15 muted=false
            granted=2 denied=CAMERA,NEARBY_WIFI_DEVICES
        """.trimIndent()

        val scrubbed = BugReportRedactor.redact(raw, maxLength = 2000)
        assertTrue(scrubbed.contains("BLE_L2CAP(psm=135,try=1)"))
        assertTrue(scrubbed.contains("code=2"))
        assertTrue(scrubbed.contains("route=8 supported=15 muted=false"))
        assertTrue(scrubbed.contains("granted=2 denied=CAMERA,NEARBY_WIFI_DEVICES"))
        assertFalse(scrubbed.contains("MyOfficePixel"))
        assertFalse(scrubbed.contains("192.168.49.1"))
        assertFalse(scrubbed.contains("CC:DD:EE"))
        assertTrue(scrubbed.contains("[IP]"))
        assertTrue(scrubbed.contains("AA:BB:**:**:**:FF"))
    }

    @Test
    fun `BugReportRedactor preserves spoof, slow throughput, and hotspot wake telemetry while scrubbing accidental leaks`() {
        BugReportRedactor.registerSensitiveTerms(listOf("AttackerPhone", "DIRECT-XY-SecretAP"))

        val raw = """
            Blocked TLS certificate mismatch (possible spoof/MITM) | version=2 expected=a1b2c3d4 observed=deadbeef peer=AttackerPhone
            BLE beacon failed blind-tag verification | rssi=-58 role=HUB hasPsm=true
            Rejected CapabilityMatrixPacket from unauthenticated peer | ip=10.42.0.99 mac=11:22:33:44:55:66
            HTTP file upload completed slowly | bytes=3119513 elapsedMs=3500 avgMbPerSec=0.85
            System tethered hotspot started | band=5 GHz qsTile=true ssid="DIRECT-XY-SecretAP" password="pass1234"
        """.trimIndent()

        val scrubbed = BugReportRedactor.redact(raw, maxLength = 2500)
        assertTrue(scrubbed.contains("expected=a1b2c3d4 observed=deadbeef"))
        assertTrue(scrubbed.contains("rssi=-58 role=HUB hasPsm=true"))
        assertTrue(scrubbed.contains("bytes=3119513 elapsedMs=3500 avgMbPerSec=0.85"))
        assertTrue(scrubbed.contains("band=5 GHz qsTile=true"))

        assertFalse(scrubbed.contains("AttackerPhone"))
        assertFalse(scrubbed.contains("10.42.0.99"))
        assertFalse(scrubbed.contains("33:44:55"))
        assertFalse(scrubbed.contains("DIRECT-XY-SecretAP"))
        assertFalse(scrubbed.contains("pass1234"))
        assertTrue(scrubbed.contains("11:22:**:**:**:66"))
        assertTrue(scrubbed.contains("[IP]"))
        assertTrue(scrubbed.contains("[REDACTED]"))
    }

    @Test
    fun `BugReportRedactor caps dynamic terms at 128 without unbounded retention`() {
        val terms = (1..150).map { "PeerDeviceName_$it" }
        BugReportRedactor.registerSensitiveTerms(terms)

        val sample = "old=PeerDeviceName_1 new=PeerDeviceName_150"
        val scrubbed = BugReportRedactor.redact(sample, maxLength = 500)
        assertTrue("Oldest evicted term beyond 128 cap should not remain retained", scrubbed.contains("PeerDeviceName_1"))
        assertFalse("Most recent term must remain actively redacted", scrubbed.contains("PeerDeviceName_150"))
    }

    @Test
    fun `BugReportRecorder persists crashes and manual reports, omits hardware model, and re-redacts dynamic terms on async export`() = runBlocking {
        val dir = tempFolder.newFolder("diag")
        BugReportRecorder.initForTesting(dir, appVersion = "2.4.0", androidSdk = 35)
        BugReportRecorder.clearAll()
        BugReportRecorder.setRecordingEnabled(false)

        // Normal activity ignored when recording is disabled
        BugReportRecorder.record(
            level = BugReportLevel.ACTIVITY,
            category = BugReportCategory.UI,
            summary = "Ignored activity"
        )
        assertEquals(0, BugReportRecorder.entries.value.size)

        // Manual user report is always persisted and redacted
        val saved = BugReportRecorder.addManualReport(
            category = BugReportCategory.PAIRING,
            feature = "QR Pairing",
            summary = "PIN did not appear for LateRegisteredPeer",
            description = "Called +91 98765 43210 with token=abc12345 from /storage/emulated/0/DCIM/photo.png"
        )
        assertTrue(saved)

        // Uncaught crash is always persisted synchronously with redacted stack trace
        BugReportRecorder.recordCrash(
            threadName = "main",
            throwable = IllegalStateException("Auth failed for user@example.com password=hunter2")
        )

        // Reload from disk into a fresh state
        BugReportRecorder.initForTesting(dir, appVersion = "2.4.0", androidSdk = 35)
        val reloaded = BugReportRecorder.entries.value
        assertEquals(2, reloaded.size)
        assertEquals(BugReportLevel.CRASH, reloaded[0].level)
        assertFalse(reloaded[0].detail.contains("user@example.com"))
        assertFalse(reloaded[0].stackTrace.contains("hunter2"))
        assertEquals(BugReportLevel.MANUAL, reloaded[1].level)
        assertFalse(reloaded[1].detail.contains("98765 43210"))
        assertFalse(reloaded[1].detail.contains("abc12345"))
        assertFalse(reloaded[1].detail.contains("photo.png"))

        // Register a peer name *after* recording and verify export retroactively scrubs it
        BugReportRedactor.registerSensitiveTerms(listOf("LateRegisteredPeer"))

        val exported = BugReportRecorder.exportFormattedReportAsync()
        assertTrue(exported.contains("Bridge Diagnostic Bug Report"))
        assertTrue(exported.contains("Android API: 35 | App: 2.4.0"))
        assertFalse(exported.contains("Device:"))
        assertFalse(exported.contains("LateRegisteredPeer"))
        assertTrue(exported.contains("[PRIVATE_VALUE]"))
        assertTrue(exported.contains("Crash: IllegalStateException"))

        BugReportRecorder.setRecordingEnabled(true)
        BugReportRecorder.clearAll()
    }
}
