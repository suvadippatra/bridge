package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.files.AuthenticatedNanoHttpServer
import com.omni.bridge.transport.CanonicalPeerResolver
import com.omni.bridge.transport.TempGuestControlSignal
import com.omni.bridge.transport.UnifiedDiscoveryArbiter
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnifiedPairingAndQuickShareTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(BridgeSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun canonicalPeerResolver_normalizesIpv6MappedAndDeduplicatesAliases() {
        assertEquals("192.168.49.10", CanonicalPeerResolver.normalizeClientIp("::ffff:192.168.49.10"))
        assertEquals("192.168.1.42", CanonicalPeerResolver.normalizeClientIp("[::FFFF:192.168.1.42%wlan0]"))
        assertEquals("10.0.0.5", CanonicalPeerResolver.normalizeClientIp(" 10.0.0.5 "))

        val resolver = CanonicalPeerResolver()
        resolver.registerAliases(
            canonicalDeviceId = "node-alpha-1234",
            btClassicMac = "AA:BB:CC:DD:EE:FF",
            bleMac = "11:22:33:44:55:66",
            wifiDirectMac = "99:88:77:66:55:44",
            ipAddress = "::ffff:192.168.49.20"
        )

        assertEquals("node-alpha-1234", resolver.resolveCanonicalId(btMac = "aa:bb:cc:dd:ee:ff"))
        assertEquals("node-alpha-1234", resolver.resolveCanonicalId(bleMac = "11:22:33:44:55:66"))
        assertEquals("node-alpha-1234", resolver.resolveCanonicalId(wifiDirectMac = "99:88:77:66:55:44"))
        assertEquals("node-alpha-1234", resolver.resolveCanonicalId(ipAddress = "192.168.49.20"))
        assertEquals("node-alpha-1234", resolver.resolveCanonicalId(deviceId = "alpha"))
        resolver.forgetPeer("node-alpha-1234")
        assertNull(resolver.resolveCanonicalId(btMac = "AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun discoveryArbiter_guardsNetworkBindingLeasesAndSingleSwapBle() {
        val arbiter = UnifiedDiscoveryArbiter()
        val pauseCount = AtomicInteger(0)
        val resumeCount = AtomicInteger(0)
        arbiter.registerBridgeBleHooks(
            onPauseForQuickShare = { pauseCount.incrementAndGet() },
            onResumeAfterQuickShare = { resumeCount.incrementAndGet() }
        )

        assertTrue(arbiter.yieldBleSlotToQuickShare())
        assertFalse(arbiter.yieldBleSlotToQuickShare())
        assertEquals(1, pauseCount.get())

        arbiter.releaseBleSlotFromQuickShare()
        arbiter.releaseBleSlotFromQuickShare()
        assertEquals(1, resumeCount.get())

        arbiter.acquireNetworkBindingLease("pair-p2p")
        arbiter.acquireNetworkBindingLease("quick-share")
        assertEquals(2, arbiter.activeNetworkLeaseCount())
        assertFalse(arbiter.canClearGlobalNetworkBinding())

        assertFalse(arbiter.releaseNetworkBindingLease("pair-p2p", null))
        assertEquals(1, arbiter.activeNetworkLeaseCount())
        assertTrue(arbiter.releaseNetworkBindingLease("quick-share", null))
        assertEquals(0, arbiter.activeNetworkLeaseCount())
        assertTrue(arbiter.canClearGlobalNetworkBinding())
    }

    @Test
    fun settingsStore_preservesHubRoleWhileExposingSimultaneousDiscoveryFilterAndAccessDefaults() {
        val store = BridgeSettingsStore(context)
        assertTrue(store.resolveIsHubRole())
        assertEquals(TopologyMode.SIMULTANEOUS, store.resolveDiscoveryRoleFilter())
        assertTrue(store.showAllDiscoveryRoles.value)

        store.setShowAllDiscoveryRoles(false)
        assertFalse(store.showAllDiscoveryRoles.value)

        val restricted = PeerAccessPermissions(
            allowCalls = true,
            allowContacts = false,
            allowSms = false,
            allowFiles = true
        )
        store.setDefaultAccessPermissions(restricted)
        assertEquals(restricted, store.defaultAccessPermissions.value)

        store.upsertSavedPeer(
            SavedPeerRecord(
                deviceId = "peer-1",
                customName = "Desk",
                btMac = "AA:BB:CC:00:00:01"
            )
        )
        assertTrue(store.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.FILES))

        store.updatePeerAccessPermissions("peer-1", PeerAccessPermissions(allowFiles = false, allowSms = false))
        assertFalse(store.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.FILES))
        assertFalse(store.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.SMS))
        assertTrue(store.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.CALLS))
        assertTrue(store.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.CONTACTS))

        // Reload from prefs to confirm persistence
        val reloaded = BridgeSettingsStore(context)
        assertFalse(reloaded.showAllDiscoveryRoles.value)
        assertEquals(restricted, reloaded.defaultAccessPermissions.value)
        assertFalse(reloaded.isPermissionAllowedForPeer("peer-1", PeerAccessPermission.FILES))
    }

    @Test
    fun httpServer_blocksIpv6MappedPeerWith403WhenFilesAccessDisabled() {
        var filesAllowed = false
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { tempFolder.root },
            sessionTokenProvider = { "valid-token" },
            authorizedPeerIpsProvider = { setOf("::ffff:192.168.49.10") },
            peerIdByIpProvider = { ip -> if (ip == "192.168.49.10") "peer-blocked" else null },
            isFilesAllowedForPeer = { peerId -> if (peerId == "peer-blocked") filesAllowed else true }
        )

        val blockedResp = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/api/list",
                remoteIp = "::ffff:192.168.49.10",
                reqHeaders = mapOf("x-bridge-token" to "valid-token")
            )
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, blockedResp.status)
        val body = blockedResp.data.bufferedReader().use { it.readText() }
        assertTrue(body.contains("files_access_disabled"))

        filesAllowed = true
        val allowedResp = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/api/list",
                remoteIp = "::ffff:192.168.49.10",
                reqHeaders = mapOf("x-bridge-token" to "valid-token")
            )
        )
        assertEquals(NanoHTTPD.Response.Status.OK, allowedResp.status)
    }

    @Test
    fun quickShareHandshakePackets_roundTripChallengeFields() {
        val json = Json { ignoreUnknownKeys = true }
        val challenge = TempGuestControlSignal(
            type = TempGuestControlSignal.TYPE_AUTH_CHALLENGE,
            sessionId = "sess-1",
            senderDeviceId = "host-1",
            passcodeSalt = "salt-abc",
            challengeNonceHex = "deadbeef",
            hostDeviceId = "host-1"
        )
        val encoded = json.encodeToString(challenge)
        val decoded = json.decodeFromString<TempGuestControlSignal>(encoded)
        assertEquals(TempGuestControlSignal.TYPE_AUTH_CHALLENGE, decoded.type)
        assertEquals("salt-abc", decoded.passcodeSalt)
        assertEquals("deadbeef", decoded.challengeNonceHex)
        assertEquals("host-1", decoded.hostDeviceId)
    }

    @Test
    fun connectAttemptState_tracksActiveAndTerminalStages() {
        val activeStages = listOf(
            ConnectAttemptStage.RESOLVING,
            ConnectAttemptStage.JOINING_LINK,
            ConnectAttemptStage.CONNECTING,
            ConnectAttemptStage.AUTH_VERIFY,
            ConnectAttemptStage.SYNCING
        )
        activeStages.forEach { stage ->
            assertTrue(ConnectAttemptState(peerKey = "p1", stage = stage).isActive)
        }
        val terminalStages = listOf(
            ConnectAttemptStage.IDLE,
            ConnectAttemptStage.CONNECTED,
            ConnectAttemptStage.FAILED,
            ConnectAttemptStage.CANCELLED
        )
        terminalStages.forEach { stage ->
            assertFalse(ConnectAttemptState(peerKey = "p1", stage = stage).isActive)
        }
    }

    @Test
    fun savedPeerRecord_defaultsPairwiseSecretBlankAndAllAccessAllowed() {
        val record = SavedPeerRecord(deviceId = "peer-legacy", customName = "Phone")
        assertEquals("", record.pairwiseSecretHex)
        val perms = record.accessPermissions()
        assertNotNull(perms)
        assertTrue(perms.allowCalls && perms.allowContacts && perms.allowSms && perms.allowFiles)
    }

    private class FakeHttpSession(
        private val httpMethod: NanoHTTPD.Method,
        private val requestUri: String,
        private val remoteIp: String,
        private val reqHeaders: Map<String, String> = emptyMap(),
        private val reqParams: Map<String, String> = emptyMap()
    ) : NanoHTTPD.IHTTPSession {
        override fun execute() = Unit
        override fun getCookies(): NanoHTTPD.CookieHandler? = null
        override fun getHeaders(): Map<String, String> = reqHeaders
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getMethod(): NanoHTTPD.Method = httpMethod
        @Deprecated("Deprecated in NanoHTTPD")
        override fun getParms(): Map<String, String> = reqParams
        override fun getParameters(): Map<String, List<String>> = reqParams.mapValues { listOf(it.value) }
        override fun getQueryParameterString(): String = ""
        override fun getUri(): String = requestUri
        override fun parseBody(files: MutableMap<String, String>?) = Unit
        override fun getRemoteIpAddress(): String = remoteIp
        override fun getRemoteHostName(): String = remoteIp
    }
}
