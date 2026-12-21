package com.omni.bridge.diagnostics

import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Strips personal information, contacts, phone numbers, SMS content, emails,
 * credentials, tokens, passphrases, PINs/OTPs, file paths, IP addresses, URLs,
 * private keys, peer/device names, and secret blobs before storing or exporting.
 */
object BugReportRedactor {

    private val dynamicSensitiveTerms = CopyOnWriteArraySet<String>()

    private val PEM_BLOCK_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val URL_SECRET_PARAM_REGEX = Regex(
        """([#?&](?:token|auth|session_?token|access_?token|secret|key|api_?key|sig|signature|pass|password|passphrase|pin|code|otp|hmac)=)([^&#\s]+)""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val FULL_URL_REGEX = Regex(
        """\b(?:https?|wss?|ftp)://[^\s)>\]"']+""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val CONTENT_OR_FILE_URI_REGEX = Regex(
        """\b(?:content|file)://[^\s,;)'"\]]+""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val FILESYSTEM_PATH_REGEX = Regex(
        """(?<![A-Za-z0-9_])/(?:storage|sdcard|mnt|data|Users|home|var/mobile)/[^\s,;)'"\]]+"""
    )

    private val JWT_REGEX = Regex(
        """\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\b"""
    )

    private val BEARER_TOKEN_REGEX = Regex(
        """\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val KEY_VALUE_SECRET_REGEX = Regex(
        """\b(password|passphrase|passwd|pwd|token|sessionAuthToken|activeWebClientToken|pairwiseSecret(?:Hex)?|groupKey|secret|api[_-]?key|authorization|hmac|otp|pin|verification[_-]?code|wifiPassphrase|hotspotPassword|private[_-]?key|phone(?:Number)?|mobile|mob(?:ile)?_?no|contact(?:Name)?|caller(?:Name|Id|Number)?|sender(?:Number|Name)?|recipient|sms(?:Body|Text)?|msgBody|email|ssid|bssid|wifiSsid|directSsid|savedHotspotSsid|peerName|deviceName|customName|displayName|fileName|targetNcmHost|senderIp|peerIp|ipAddress|hostIp)\s*([=:])\s*("[^"]*"|'[^']*'|[^\s,;}\]]+)""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val OTP_CONTEXT_REGEX = Regex(
        """\b(otp|pin|passcode|verification\s*code|pair(?:ing)?\s*code)\b([^0-9A-Za-z]{0,8})(\d{4,8})\b""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val EMAIL_REGEX = Regex(
        """\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b"""
    )

    // Matches international/local phone numbers (+1 555-123-4567, (987) 654-3210, 9876543210)
    // without colliding with short IDs, ports, byte counts, or HH:mm:ss timestamps.
    private val PHONE_PLUS_REGEX = Regex(
        """\+\d[\d\s().-]{6,}\d"""
    )
    private val PHONE_GROUPED_REGEX = Regex(
        """(?<!\w)(?:\(\d{2,4}\)\s?|\d{2,4}[-\s])\d{3,4}[-\s]\d{3,4}(?!\w)"""
    )
    private val PHONE_PLAIN_10_TO_15_REGEX = Regex(
        """(?<![A-Za-z0-9._:-])\d{10,15}(?![A-Za-z0-9._:-])"""
    )

    private val MAC_ADDRESS_REGEX = Regex(
        """\b([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}):[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:([0-9A-Fa-f]{2})\b"""
    )

    private val IPV4_REGEX = Regex(
        """\b(?:(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|[01]?\d\d?)(?::\d{1,5})?\b"""
    )

    private val IPV6_REGEX = Regex(
        """(?<![A-Za-z0-9:*])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{0,4}(?::[0-9A-Fa-f]{1,4}){0,5}|:(?::[0-9A-Fa-f]{1,4}){1,7}|(?:[0-9A-Fa-f]{1,4}:){1,7}:)(?:%[A-Za-z0-9._-]+)?(?![A-Za-z0-9:*])"""
    )

    private val LONG_HEX_SECRET_REGEX = Regex(
        """\b[0-9A-Fa-f]{32,}\b"""
    )

    private val BASE64_SECRET_REGEX = Regex(
        """(?<![A-Za-z0-9._/])[A-Za-z0-9+/_-]{24,}={1,2}(?![A-Za-z0-9])"""
    )

    private const val MAX_FIELD_LENGTH = 600
    private const val MAX_STACK_LENGTH = 2_400

    fun registerSensitiveTerms(terms: Collection<String>) {
        terms.forEach { term ->
            val clean = term.trim()
            if (clean.length >= 4 && !clean.equals("Bridge", ignoreCase = true)) {
                dynamicSensitiveTerms.add(clean)
            }
        }
    }

    fun clearSensitiveTermsForTesting() {
        dynamicSensitiveTerms.clear()
    }

    fun redact(raw: String, maxLength: Int = MAX_FIELD_LENGTH): String {
        if (raw.isBlank()) return ""
        var out = raw.trim()
        out = PEM_BLOCK_REGEX.replace(out, "[PRIVATE_KEY_REDACTED]")
        out = URL_SECRET_PARAM_REGEX.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = JWT_REGEX.replace(out, "[JWT_REDACTED]")
        out = BEARER_TOKEN_REGEX.replace(out) { "${it.groupValues[1]} [REDACTED]" }
        out = KEY_VALUE_SECRET_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]" }
        out = CONTENT_OR_FILE_URI_REGEX.replace(out, "[URI_PATH]")
        out = FULL_URL_REGEX.replace(out, "[URL_REDACTED]")
        out = FILESYSTEM_PATH_REGEX.replace(out, "[PATH]")
        out = OTP_CONTEXT_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}[CODE]" }
        out = EMAIL_REGEX.replace(out, "[EMAIL]")
        out = PHONE_PLUS_REGEX.replace(out, "[PHONE]")
        out = PHONE_GROUPED_REGEX.replace(out, "[PHONE]")
        out = PHONE_PLAIN_10_TO_15_REGEX.replace(out, "[PHONE]")
        out = MAC_ADDRESS_REGEX.replace(out) { "${it.groupValues[1]}:**:**:**:${it.groupValues[2]}" }
        out = IPV4_REGEX.replace(out, "[IP]")
        out = IPV6_REGEX.replace(out, "[IPv6]")
        out = LONG_HEX_SECRET_REGEX.replace(out, "[SECRET_HEX]")
        out = BASE64_SECRET_REGEX.replace(out, "[SECRET_B64]")

        if (dynamicSensitiveTerms.isNotEmpty()) {
            dynamicSensitiveTerms.sortedByDescending { it.length }.forEach { term ->
                if (out.contains(term, ignoreCase = true)) {
                    out = out.replace(term, "[PRIVATE_VALUE]", ignoreCase = true)
                }
            }
        }
        return if (out.length > maxLength) out.take(maxLength) + "…" else out
    }

    fun redactStackTrace(throwable: Throwable, maxFrames: Int = 18): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        pw.println("${throwable.javaClass.name}: ${redact(throwable.message.orEmpty(), 220)}")
        throwable.stackTrace.take(maxFrames).forEach { frame ->
            pw.println("  at ${frame.className}.${frame.methodName}(${frame.fileName ?: "unknown"}:${frame.lineNumber})")
        }
        val cause = throwable.cause
        if (cause != null && cause !== throwable) {
            pw.println("Caused by: ${cause.javaClass.name}: ${redact(cause.message.orEmpty(), 180)}")
            cause.stackTrace.take(6).forEach { frame ->
                pw.println("  at ${frame.className}.${frame.methodName}(${frame.fileName ?: "unknown"}:${frame.lineNumber})")
            }
        }
        pw.flush()
        return redact(sw.toString(), MAX_STACK_LENGTH)
    }
}
