package com.omni.bridge.network

import android.content.Context
import android.util.Base64
import com.omni.bridge.security.TinkEncryptedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class SmtpSecurityMode {
    SMTPS_465,
    STARTTLS_587
}

data class SmtpCredentials(
    val host: String,
    val port: Int = 465,
    val username: String,
    val password: String,
    val fromAddress: String = username,
    val securityMode: SmtpSecurityMode = if (port == 465) SmtpSecurityMode.SMTPS_465 else SmtpSecurityMode.STARTTLS_587
)

data class EmailSendResult(
    val success: Boolean,
    val errorMessage: String? = null
)

/**
 * Optional Pro Tools background email sender supporting SMTPS (`:465`) and STARTTLS (`:587`),
 * with credentials stored encrypted at rest in [TinkEncryptedPrefs].
 */
class RemoteMailRelay(context: Context) {

    private val encryptedPrefs = TinkEncryptedPrefs(
        context = context.applicationContext,
        prefsName = PREFS_NAME
    )

    fun saveCredentials(credentials: SmtpCredentials) {
        encryptedPrefs.edit()
            .putString(KEY_HOST, credentials.host.trim())
            .putInt(KEY_PORT, credentials.port)
            .putString(KEY_USERNAME, credentials.username.trim())
            .putString(KEY_PASSWORD, credentials.password)
            .putString(KEY_FROM_ADDRESS, credentials.fromAddress.trim().ifBlank { credentials.username.trim() })
            .putString(KEY_SECURITY_MODE, credentials.securityMode.name)
            .apply()
    }

    fun loadCredentials(): SmtpCredentials? {
        val host = encryptedPrefs.getString(KEY_HOST, null)?.trim().orEmpty()
        val username = encryptedPrefs.getString(KEY_USERNAME, null)?.trim().orEmpty()
        val password = encryptedPrefs.getString(KEY_PASSWORD, null).orEmpty()
        if (host.isBlank() || username.isBlank() || password.isBlank()) return null

        val port = encryptedPrefs.getInt(KEY_PORT, 465).coerceIn(1, 65535)
        val fromAddress = encryptedPrefs.getString(KEY_FROM_ADDRESS, null)?.trim()
            ?.takeIf { it.isNotBlank() } ?: username
        val modeName = encryptedPrefs.getString(KEY_SECURITY_MODE, null)
        val mode = runCatching {
            if (modeName != null) SmtpSecurityMode.valueOf(modeName) else null
        }.getOrNull() ?: if (port == 465) SmtpSecurityMode.SMTPS_465 else SmtpSecurityMode.STARTTLS_587

        return SmtpCredentials(
            host = host,
            port = port,
            username = username,
            password = password,
            fromAddress = fromAddress,
            securityMode = mode
        )
    }

    fun hasCredentials(): Boolean = loadCredentials() != null

    fun clearCredentials() {
        encryptedPrefs.edit()
            .remove(KEY_HOST)
            .remove(KEY_PORT)
            .remove(KEY_USERNAME)
            .remove(KEY_PASSWORD)
            .remove(KEY_FROM_ADDRESS)
            .remove(KEY_SECURITY_MODE)
            .apply()
    }

    suspend fun sendEmail(
        toAddress: String,
        subject: String,
        body: String,
        credentialsOverride: SmtpCredentials? = null
    ): EmailSendResult = withContext(Dispatchers.IO) {
        val creds = credentialsOverride ?: loadCredentials()
            ?: return@withContext EmailSendResult(false, "SMTP credentials not configured")

        val cleanTo = sanitizeHeaderValue(toAddress)
        val cleanFrom = sanitizeHeaderValue(creds.fromAddress.ifBlank { creds.username })
        val cleanSubject = sanitizeHeaderValue(subject)
        if (cleanTo.isBlank() || !cleanTo.contains("@")) {
            return@withContext EmailSendResult(false, "Invalid recipient email address")
        }
        if (creds.host.isBlank() || creds.username.isBlank() || creds.password.isBlank()) {
            return@withContext EmailSendResult(false, "Incomplete SMTP credentials")
        }

        var plainSocket: Socket? = null
        var tlsSocket: SSLSocket? = null
        try {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val activeSocket: Socket
            val reader: BufferedReader
            val writer: BufferedWriter

            if (creds.securityMode == SmtpSecurityMode.SMTPS_465 || creds.port == 465) {
                val raw = Socket()
                raw.connect(InetSocketAddress(creds.host, creds.port), CONNECT_TIMEOUT_MS)
                raw.soTimeout = READ_TIMEOUT_MS
                plainSocket = raw
                val ssl = (sslFactory.createSocket(raw, creds.host, creds.port, true) as SSLSocket).apply {
                    soTimeout = READ_TIMEOUT_MS
                    configureHostnameVerification(this)
                    startHandshake()
                }
                tlsSocket = ssl
                activeSocket = ssl
                reader = BufferedReader(InputStreamReader(activeSocket.getInputStream(), StandardCharsets.UTF_8))
                writer = BufferedWriter(OutputStreamWriter(activeSocket.getOutputStream(), StandardCharsets.UTF_8))
                expectCode(readSmtpResponse(reader), 220, "SMTPS greeting")
                sendCommand(writer, "EHLO localhost")
                expectCode(readSmtpResponse(reader), 250, "EHLO")
            } else {
                val raw = Socket().apply {
                    connect(InetSocketAddress(creds.host, creds.port), CONNECT_TIMEOUT_MS)
                    soTimeout = READ_TIMEOUT_MS
                }
                plainSocket = raw
                val preReader = BufferedReader(InputStreamReader(raw.getInputStream(), StandardCharsets.UTF_8))
                val preWriter = BufferedWriter(OutputStreamWriter(raw.getOutputStream(), StandardCharsets.UTF_8))
                expectCode(readSmtpResponse(preReader), 220, "SMTP greeting")
                sendCommand(preWriter, "EHLO localhost")
                expectCode(readSmtpResponse(preReader), 250, "EHLO")
                sendCommand(preWriter, "STARTTLS")
                expectCode(readSmtpResponse(preReader), 220, "STARTTLS")

                val ssl = (sslFactory.createSocket(raw, creds.host, creds.port, true) as SSLSocket).apply {
                    soTimeout = READ_TIMEOUT_MS
                    configureHostnameVerification(this)
                    startHandshake()
                }
                tlsSocket = ssl
                activeSocket = ssl
                reader = BufferedReader(InputStreamReader(activeSocket.getInputStream(), StandardCharsets.UTF_8))
                writer = BufferedWriter(OutputStreamWriter(activeSocket.getOutputStream(), StandardCharsets.UTF_8))
                sendCommand(writer, "EHLO localhost")
                expectCode(readSmtpResponse(reader), 250, "EHLO after STARTTLS")
            }

            sendCommand(writer, "AUTH LOGIN")
            expectCode(readSmtpResponse(reader), 334, "AUTH LOGIN")
            sendCommand(writer, base64Utf8(creds.username))
            expectCode(readSmtpResponse(reader), 334, "AUTH username")
            sendCommand(writer, base64Utf8(creds.password))
            expectCode(readSmtpResponse(reader), 235, "AUTH password")

            sendCommand(writer, "MAIL FROM:<$cleanFrom>")
            expectCode(readSmtpResponse(reader), 250, "MAIL FROM")
            sendCommand(writer, "RCPT TO:<$cleanTo>")
            expectCode(readSmtpResponse(reader), 250, "RCPT TO")
            sendCommand(writer, "DATA")
            expectCode(readSmtpResponse(reader), 354, "DATA")

            val rfc2822Date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())

            val headerBlock = buildString {
                append("From: <").append(cleanFrom).append(">\r\n")
                append("To: <").append(cleanTo).append(">\r\n")
                append("Subject: ").append(cleanSubject).append("\r\n")
                append("Date: ").append(rfc2822Date).append("\r\n")
                append("MIME-Version: 1.0\r\n")
                append("Content-Type: text/plain; charset=UTF-8\r\n")
                append("\r\n")
            }
            writer.write(headerBlock)

            val normalizedBody = body.replace("\r\n", "\n").replace("\r", "\n")
            normalizedBody.split("\n").forEach { line ->
                if (line.startsWith(".")) {
                    writer.write(".")
                }
                writer.write(line)
                writer.write("\r\n")
            }
            writer.write(".\r\n")
            writer.flush()
            expectCode(readSmtpResponse(reader), 250, "DATA end")

            runCatching {
                sendCommand(writer, "QUIT")
                readSmtpResponse(reader)
            }
            EmailSendResult(success = true)
        } catch (e: Exception) {
            EmailSendResult(success = false, errorMessage = e.message ?: "SMTP send failed")
        } finally {
            runCatching { tlsSocket?.close() }
            runCatching { plainSocket?.close() }
        }
    }

    internal fun configureHostnameVerification(socket: SSLSocket) {
        val params = socket.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        socket.sslParameters = params
    }

    private fun sendCommand(writer: BufferedWriter, command: String) {
        writer.write(command)
        writer.write("\r\n")
        writer.flush()
    }

    private fun readSmtpResponse(reader: BufferedReader): Pair<Int, String> {
        val sb = StringBuilder()
        var code = -1
        while (true) {
            val line = reader.readLine() ?: throw IllegalStateException("SMTP connection closed unexpectedly")
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
            if (line.length >= 3) {
                val parsed = line.substring(0, 3).toIntOrNull()
                if (parsed != null) code = parsed
            }
            if (line.length < 4 || line[3] != '-') {
                break
            }
        }
        return code to sb.toString()
    }

    private fun expectCode(response: Pair<Int, String>, expectedCode: Int, stage: String) {
        if (response.first != expectedCode) {
            throw IllegalStateException("SMTP $stage failed (${response.first}): ${response.second}")
        }
    }

    private fun base64Utf8(value: String): String =
        Base64.encodeToString(value.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)

    private fun sanitizeHeaderValue(raw: String): String =
        raw.replace("\r", "").replace("\n", "").trim()

    companion object {
        private const val PREFS_NAME = "bridge_pro_mail_creds"
        private const val KEY_HOST = "smtp_host"
        private const val KEY_PORT = "smtp_port"
        private const val KEY_USERNAME = "smtp_username"
        private const val KEY_PASSWORD = "smtp_password"
        private const val KEY_FROM_ADDRESS = "smtp_from_address"
        private const val KEY_SECURITY_MODE = "smtp_security_mode"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 15_000
    }
}
