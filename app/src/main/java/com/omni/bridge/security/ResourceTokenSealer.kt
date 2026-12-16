package com.omni.bridge.security

import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class SealedResourceType {
    FILE,
    THUMBNAIL,
    MMS_PART,
    CONTACT_PHOTO,
    MEDIA_URI
}

typealias ResourceKind = SealedResourceType
typealias ResourceDescriptor = SealedResourceDescriptor

@Serializable
data class SealedResourceDescriptor(
    val type: SealedResourceType,
    val targetPathOrUri: String,
    val mimeType: String = "application/octet-stream",
    val peerDeviceId: String = "",
    val sizePx: Int = 0,
    val issuedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = System.currentTimeMillis() + ResourceTokenSealer.DEFAULT_TTL_MS
) {
    val kind: SealedResourceType get() = type
    val target: String get() = targetPathOrUri
}

/**
 * Encrypted resource token generator and verifier for Bridge HTTP/WebSocket streams.
 *
 * Instead of exposing raw filesystem paths (`/storage/emulated/0/...`) or raw `content://mms/part/12`
 * URIs in HTTP/WebSocket query strings, [ResourceTokenSealer] seals a [SealedResourceDescriptor]
 * using [XChaCha20Poly1305Engine] into a URL-safe Base64 token (`?id=<sealed_token>`).
 *
 * Compatible with Android 8.0+ (SDK 26..35).
 */
object ResourceTokenSealer {

    const val DEFAULT_TTL_MS = 15L * 60L * 1000L // 15 minutes
    private const val AAD_CONTEXT = "bridge-sealed-resource-v1"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var defaultProcessSecret: ByteArray = XChaCha20Poly1305Engine.generateKey()

    @Deprecated("Use an explicit session secret; runtime fallback removed from HTTP server endpoints")
    val runtimeFallbackSecretToken: String by lazy {
        Base64.encodeToString(
            defaultProcessSecret,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    fun resolveKey(sessionSecret: String?): ByteArray {
        val material = if (!sessionSecret.isNullOrBlank()) {
            sessionSecret.trim().toByteArray(Charsets.UTF_8)
        } else {
            defaultProcessSecret
        }
        return deriveHkdfSessionKey32(material)
    }

    /**
     * Derives a 32-byte AEAD key via HKDF-SHA256 bound to [AAD_CONTEXT].
     * Returns null when [sessionSecret] is null or blank (fail-closed).
     */
    fun resolveStrictKeyOrNull(sessionSecret: String?): ByteArray? {
        val clean = sessionSecret?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return deriveHkdfSessionKey32(clean.toByteArray(Charsets.UTF_8))
    }

    private fun deriveHkdfSessionKey32(ikm: ByteArray): ByteArray =
        BlindTagGenerator.hkdfSha256(
            ikm = ikm,
            salt = HKDF_SALT,
            info = AAD_CONTEXT.toByteArray(Charsets.UTF_8),
            length = XChaCha20Poly1305Engine.KEY_BYTES
        )

    /**
     * Fail-closed resource sealer: requires an explicit non-blank [sessionSecret] or 32-byte [key32].
     * Returns null instead of falling back to any process-wide secret.
     */
    fun sealResourceStrict(
        type: SealedResourceType = SealedResourceType.FILE,
        kind: SealedResourceType = type,
        targetPathOrUri: String,
        mimeType: String = "application/octet-stream",
        peerDeviceId: String = "",
        sizePx: Int = 0,
        sessionSecret: String? = null,
        key32: ByteArray? = null,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val effectiveKey = key32?.takeIf { it.size == XChaCha20Poly1305Engine.KEY_BYTES }
            ?: resolveStrictKeyOrNull(sessionSecret)
            ?: return null
        return sealWithKey(
            effectiveKey = effectiveKey,
            type = type,
            kind = kind,
            targetPathOrUri = targetPathOrUri,
            mimeType = mimeType,
            peerDeviceId = peerDeviceId,
            sizePx = sizePx,
            ttlMs = ttlMs,
            nowMs = nowMs
        )
    }

    /**
     * Seals a file path or content URI into a URL-safe Base64 XChaCha20-Poly1305 encrypted token.
     */
    fun sealResource(
        type: SealedResourceType = SealedResourceType.FILE,
        kind: SealedResourceType = type,
        targetPathOrUri: String,
        mimeType: String = "application/octet-stream",
        peerDeviceId: String = "",
        sizePx: Int = 0,
        sessionSecret: String? = null,
        key32: ByteArray? = null,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val effectiveKey = key32?.takeIf { it.size == XChaCha20Poly1305Engine.KEY_BYTES }
            ?: resolveKey(sessionSecret)
        return sealWithKey(
            effectiveKey = effectiveKey,
            type = type,
            kind = kind,
            targetPathOrUri = targetPathOrUri,
            mimeType = mimeType,
            peerDeviceId = peerDeviceId,
            sizePx = sizePx,
            ttlMs = ttlMs,
            nowMs = nowMs
        )
    }

    private fun sealWithKey(
        effectiveKey: ByteArray,
        type: SealedResourceType,
        kind: SealedResourceType,
        targetPathOrUri: String,
        mimeType: String,
        peerDeviceId: String,
        sizePx: Int,
        ttlMs: Long,
        nowMs: Long
    ): String {
        val effectiveType = if (kind != SealedResourceType.FILE) kind else type
        val descriptor = SealedResourceDescriptor(
            type = effectiveType,
            targetPathOrUri = targetPathOrUri,
            mimeType = mimeType,
            peerDeviceId = peerDeviceId,
            sizePx = sizePx,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs.coerceAtLeast(1_000L)
        )
        val payloadBytes = json.encodeToString(descriptor).toByteArray(Charsets.UTF_8)
        val aadBytes = AAD_CONTEXT.toByteArray(Charsets.UTF_8)
        val sealed = XChaCha20Poly1305Engine.seal(effectiveKey, payloadBytes, aadBytes)
        return Base64.encodeToString(
            sealed,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    fun sealPath(
        path: String,
        kind: SealedResourceType = SealedResourceType.FILE,
        key32: ByteArray? = null
    ): String = sealResource(
        kind = kind,
        targetPathOrUri = path,
        key32 = key32
    )

    fun sealThumbnail(
        path: String,
        sizePx: Int = 128,
        key32: ByteArray? = null
    ): String = sealResource(
        kind = SealedResourceType.THUMBNAIL,
        targetPathOrUri = path,
        mimeType = "image/jpeg",
        sizePx = sizePx,
        key32 = key32
    )

    fun sealMmsPart(
        partId: Long,
        contentType: String,
        key32: ByteArray? = null
    ): String = sealResource(
        kind = SealedResourceType.MMS_PART,
        targetPathOrUri = partId.toString(),
        mimeType = contentType,
        key32 = key32
    )

    fun sealContactPhoto(
        contactId: Long,
        key32: ByteArray? = null
    ): String = sealResource(
        kind = SealedResourceType.CONTACT_PHOTO,
        targetPathOrUri = contactId.toString(),
        mimeType = "image/jpeg",
        key32 = key32
    )

    /**
     * Fail-closed token verifier: returns null if no explicit non-blank [sessionSecret] or 32-byte [key32]
     * is supplied.
     */
    fun openResourceStrict(
        sealedToken: String,
        sessionSecret: String? = null,
        key32: ByteArray? = null,
        expectedPeerId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SealedResourceDescriptor? {
        val effectiveKey = key32?.takeIf { it.size == XChaCha20Poly1305Engine.KEY_BYTES }
            ?: resolveStrictKeyOrNull(sessionSecret)
            ?: return null
        return openWithKey(
            sealedToken = sealedToken,
            effectiveKey = effectiveKey,
            expectedPeerId = expectedPeerId,
            nowMs = nowMs
        )
    }

    /**
     * Unseals and validates a URL-safe Base64 resource token, verifying AEAD integrity,
     * expiration timestamp, and optional [expectedPeerId].
     */
    fun openResource(
        sealedToken: String,
        sessionSecret: String? = null,
        key32: ByteArray? = null,
        expectedPeerId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SealedResourceDescriptor? {
        val effectiveKey = key32?.takeIf { it.size == XChaCha20Poly1305Engine.KEY_BYTES }
            ?: resolveKey(sessionSecret)
        return openWithKey(
            sealedToken = sealedToken,
            effectiveKey = effectiveKey,
            expectedPeerId = expectedPeerId,
            nowMs = nowMs
        )
    }

    private fun openWithKey(
        sealedToken: String,
        effectiveKey: ByteArray,
        expectedPeerId: String?,
        nowMs: Long
    ): SealedResourceDescriptor? {
        val clean = sealedToken.trim()
        if (clean.isEmpty()) return null
        val sealedBytes = runCatching {
            Base64.decode(clean, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }.getOrNull() ?: return null

        val aadBytes = AAD_CONTEXT.toByteArray(Charsets.UTF_8)
        val plainBytes = XChaCha20Poly1305Engine.open(effectiveKey, sealedBytes, aadBytes) ?: return null
        val descriptor = runCatching {
            json.decodeFromString<SealedResourceDescriptor>(String(plainBytes, Charsets.UTF_8))
        }.getOrNull() ?: return null

        if (nowMs > descriptor.expiresAtMs) return null
        if (!expectedPeerId.isNullOrBlank()) {
            val expectedBytes = expectedPeerId.trim().toByteArray(Charsets.UTF_8)
            val actualBytes = descriptor.peerDeviceId.trim().toByteArray(Charsets.UTF_8)
            if (actualBytes.isEmpty() || !java.security.MessageDigest.isEqual(expectedBytes, actualBytes)) {
                return null
            }
        }
        return descriptor
    }

    fun openToken(
        sealedToken: String,
        key32: ByteArray? = null,
        sessionSecret: String? = null
    ): SealedResourceDescriptor? = openResource(
        sealedToken = sealedToken,
        sessionSecret = sessionSecret,
        key32 = key32
    )

    private val HKDF_SALT: ByteArray = "omni-bridge-hkdf-resource-v2".toByteArray(Charsets.UTF_8)
}
