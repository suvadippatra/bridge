package com.omni.bridge.audio

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import com.omni.bridge.files.RemotePreviewCacheManager
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Media3 [DataSource.Factory] that delegates local URIs (`content://`, `file://`, `asset://`)
 * to [DefaultDataSource] while serving peer `http://` and `https://` streams with
 * Bridge mutual-TLS [SSLSocketFactory] and `X-Bridge-Token` authentication headers.
 */
@OptIn(UnstableApi::class)
internal class BridgeMediaDataSourceFactory(
    private val appContext: Context,
    private val tlsSocketFactoryProvider: () -> SSLSocketFactory?,
    private val authHeadersProvider: (host: String) -> Map<String, String>
) : DataSource.Factory {

    private val localFactory = DefaultDataSource.Factory(appContext)
    private val httpUpstreamFactory = DataSource.Factory {
        BridgeTlsHttpDataSource(
            tlsSocketFactoryProvider = tlsSocketFactoryProvider,
            authHeadersProvider = authHeadersProvider
        )
    }

    override fun createDataSource(): DataSource {
        val simpleCache = RemotePreviewCacheManager.getOrCreateMediaSimpleCache(appContext)
        val cachedOrDirectHttp: DataSource = if (simpleCache != null) {
            CacheDataSource.Factory()
                .setCache(simpleCache)
                .setUpstreamDataSourceFactory(httpUpstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
        } else {
            httpUpstreamFactory.createDataSource()
        }
        return RoutingDataSource(
            localDataSource = localFactory.createDataSource(),
            httpDataSource = cachedOrDirectHttp
        )
    }

    private class RoutingDataSource(
        private val localDataSource: DataSource,
        private val httpDataSource: DataSource
    ) : DataSource {
        private var active: DataSource? = null

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            localDataSource.addTransferListener(transferListener)
            httpDataSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme?.lowercase()
            val target = if (scheme == "http" || scheme == "https") httpDataSource else localDataSource
            active = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri(): Uri? = active?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            active?.responseHeaders ?: emptyMap()

        override fun close() {
            active?.close()
            active = null
        }
    }

    private class BridgeTlsHttpDataSource(
        private val tlsSocketFactoryProvider: () -> SSLSocketFactory?,
        private val authHeadersProvider: (host: String) -> Map<String, String>
    ) : BaseDataSource(/* isNetwork = */ true) {

        private var connection: HttpURLConnection? = null
        private var inputStream: InputStream? = null
        private var currentUri: Uri? = null
        private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
        private var opened: Boolean = false

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            currentUri = dataSpec.uri
            val rawUrl = dataSpec.uri.toString()
            val host = dataSpec.uri.host.orEmpty()
            val tlsFactory = tlsSocketFactoryProvider()
            val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                requestMethod = dataSpec.httpMethodString
                if (this is HttpsURLConnection && tlsFactory != null) {
                    sslSocketFactory = tlsFactory
                    hostnameVerifier = HostnameVerifier { _, _ -> true }
                }
                for ((k, v) in authHeadersProvider(host)) {
                    setRequestProperty(k, v)
                }
                for ((k, v) in dataSpec.httpRequestHeaders) {
                    setRequestProperty(k, v)
                }
                if (dataSpec.position > 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    val rangeHeader = buildString {
                        append("bytes=").append(dataSpec.position).append('-')
                        if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                            append(dataSpec.position + dataSpec.length - 1L)
                        }
                    }
                    setRequestProperty("Range", rangeHeader)
                }
            }
            connection = conn
            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                closeConnectionQuietly()
                throw IOException("Bridge stream HTTP $responseCode for $rawUrl")
            }
            inputStream = conn.inputStream
            val contentLength = conn.contentLengthLong
            bytesRemaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                contentLength >= 0L -> contentLength
                else -> C.LENGTH_UNSET.toLong()
            }
            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            val toRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                minOf(length.toLong(), bytesRemaining).toInt()
            } else {
                length
            }
            val readCount = inputStream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
            if (readCount == -1) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong() && bytesRemaining > 0L) {
                    throw EOFException("Unexpected end of stream")
                }
                return C.RESULT_END_OF_INPUT
            }
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining -= readCount.toLong()
            }
            bytesTransferred(readCount)
            return readCount
        }

        override fun getUri(): Uri? = currentUri

        override fun getResponseHeaders(): Map<String, List<String>> =
            connection?.headerFields?.filterKeys { it != null } ?: emptyMap()

        override fun close() {
            try {
                closeConnectionQuietly()
            } finally {
                if (opened) {
                    opened = false
                    transferEnded()
                }
                currentUri = null
            }
        }

        private fun closeConnectionQuietly() {
            runCatching { inputStream?.close() }
            inputStream = null
            runCatching { connection?.disconnect() }
            connection = null
        }
    }
}
