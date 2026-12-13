package com.omni.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.omni.bridge.files.AuthenticatedNanoHttpServer
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuthenticatedNanoHttpServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun emptySessionToken_failsClosedWith403() {
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { tempFolder.root },
            sessionTokenProvider = { "" },
            authorizedPeerIpsProvider = { emptySet() }
        )

        val response = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/api/list",
                remoteIp = "192.168.1.50"
            )
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, response.status)
    }

    @Test
    fun wifiDirect192_168_49_xWithoutToken_failsWith403() {
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { tempFolder.root },
            sessionTokenProvider = { "valid-secret-token" },
            authorizedPeerIpsProvider = { setOf("192.168.49.2") }
        )

        val response = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/api/list",
                remoteIp = "192.168.49.15"
            )
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, response.status)
    }

    @Test
    fun quickShareAndSealedResourceEndpoints_enforceToken() {
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { tempFolder.root },
            sessionTokenProvider = { "valid-secret-token" },
            authorizedPeerIpsProvider = { emptySet() }
        )

        val quickResp = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/quick/share-token-123",
                remoteIp = "192.168.1.88"
            )
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, quickResp.status)

        val resourceResp = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.GET,
                requestUri = "/api/resource",
                paramsMap = mutableMapOf("id" to mutableListOf("sealed-resource-id")),
                remoteIp = "192.168.1.88"
            )
        )
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, resourceResp.status)
    }

    @Test
    fun resumeOffsetGreaterThanZeroWithoutSha256_isRejected() {
        val payload = "resumed-chunk-data".toByteArray()
        val server = AuthenticatedNanoHttpServer(
            appContext = context,
            hostname = "127.0.0.1",
            port = 0,
            rootProvider = { tempFolder.root },
            sessionTokenProvider = { "valid-secret-token" },
            authorizedPeerIpsProvider = { emptySet() }
        )

        val response = server.serve(
            FakeHttpSession(
                httpMethod = NanoHTTPD.Method.POST,
                requestUri = "/api/upload",
                headersMap = mutableMapOf(
                    "x-bridge-token" to "valid-secret-token",
                    "x-filename" to "resume_test.bin",
                    "x-resume-offset" to "64",
                    "content-length" to payload.size.toString(),
                    "content-type" to "application/octet-stream"
                ),
                remoteIp = "192.168.1.88",
                bodyBytes = payload
            )
        )
        assertNotEquals(NanoHTTPD.Response.Status.OK, response.status)
    }

    private class FakeHttpSession(
        private val httpMethod: NanoHTTPD.Method,
        private val requestUri: String,
        private val headersMap: MutableMap<String, String> = mutableMapOf(),
        private val paramsMap: MutableMap<String, MutableList<String>> = mutableMapOf(),
        private val remoteIp: String = "192.168.1.100",
        private val bodyBytes: ByteArray = ByteArray(0),
        private val queryString: String? = null
    ) : NanoHTTPD.IHTTPSession {
        private val cookieServer = object : NanoHTTPD(0) {}
        override fun execute() {}
        override fun getCookies(): NanoHTTPD.CookieHandler = cookieServer.CookieHandler(headersMap)
        override fun getHeaders(): MutableMap<String, String> = headersMap
        override fun getInputStream(): InputStream = ByteArrayInputStream(bodyBytes)
        override fun getMethod(): NanoHTTPD.Method = httpMethod
        @Deprecated("Deprecated in NanoHTTPD")
        override fun getParms(): MutableMap<String, String> =
            paramsMap.mapValues { it.value.firstOrNull().orEmpty() }.toMutableMap()
        override fun getParameters(): MutableMap<String, MutableList<String>> = paramsMap
        override fun getQueryParameterString(): String? = queryString
        override fun getUri(): String = requestUri
        override fun parseBody(files: MutableMap<String, String>) {}
        override fun getRemoteIpAddress(): String = remoteIp
        override fun getRemoteHostName(): String = remoteIp
    }
}
