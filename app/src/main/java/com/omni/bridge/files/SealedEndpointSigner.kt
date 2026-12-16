package com.omni.bridge.files

import android.net.Uri
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import com.omni.bridge.security.SealedResourceDescriptor
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Fail-closed HKDF-SHA256 URL & resource token signer/verifier for Bridge's local HTTPS
 * endpoints (`/api/resource`, `/api/proxy-uri`, `/api/thumbnail`, `/api/stream`).
 *
 * Refuses to mint or accept tokens when no active per-session secret exists.
 */
object SealedEndpointSigner {

    fun requireSessionSecret(sessionTokenProvider: () -> String?): String? =
        sessionTokenProvider()?.trim()?.takeIf { it.isNotBlank() }

    fun sealFileToken(
        sessionSecret: String?,
        targetPathOrUri: String,
        mimeType: String,
        peerDeviceId: String = "",
        ttlMs: Long = ResourceTokenSealer.DEFAULT_TTL_MS
    ): String {
        val cleanSecret = sessionSecret?.trim()?.takeIf { it.isNotBlank() } ?: return ""
        return ResourceTokenSealer.sealResourceStrict(
            kind = ResourceKind.FILE,
            targetPathOrUri = targetPathOrUri,
            mimeType = mimeType,
            peerDeviceId = peerDeviceId,
            sessionSecret = cleanSecret,
            ttlMs = ttlMs
        ).orEmpty()
    }

    fun sealThumbnailToken(
        sessionSecret: String?,
        targetPathOrUri: String,
        mimeType: String = "image/webp",
        sizePx: Int = 256,
        peerDeviceId: String = "",
        ttlMs: Long = ResourceTokenSealer.DEFAULT_TTL_MS
    ): String {
        val cleanSecret = sessionSecret?.trim()?.takeIf { it.isNotBlank() } ?: return ""
        return ResourceTokenSealer.sealResourceStrict(
            kind = ResourceKind.THUMBNAIL,
            targetPathOrUri = targetPathOrUri,
            mimeType = mimeType,
            peerDeviceId = peerDeviceId,
            sizePx = sizePx,
            sessionSecret = cleanSecret,
            ttlMs = ttlMs
        ).orEmpty()
    }

    fun isThumbnailSupportedMime(mimeType: String): Boolean =
        mimeType.startsWith("image/") ||
            mimeType.startsWith("video/") ||
            mimeType.equals("application/pdf", ignoreCase = true)

    fun buildSealedResourceUrl(
        scheme: String,
        peerHost: String,
        peerPort: Int,
        sealedToken: String
    ): String =
        "$scheme://$peerHost:$peerPort/api/resource?id=" +
            URLEncoder.encode(sealedToken, StandardCharsets.UTF_8.name())

    fun buildSealedProxyUriUrl(
        scheme: String,
        host: String,
        port: Int,
        contentUri: Uri,
        mimeType: String,
        sessionSecret: String?
    ): String? {
        val cleanSecret = sessionSecret?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val sealedToken = ResourceTokenSealer.sealResourceStrict(
            kind = ResourceKind.MEDIA_URI,
            targetPathOrUri = contentUri.toString(),
            mimeType = mimeType,
            sessionSecret = cleanSecret
        ) ?: return null
        return "$scheme://$host:$port/api/proxy-uri?id=" +
            URLEncoder.encode(sealedToken, StandardCharsets.UTF_8.name())
    }

    fun verifySealedResource(
        sealedToken: String?,
        sessionSecret: String?,
        expectedPeerId: String? = null
    ): SealedResourceDescriptor? {
        val cleanToken = sealedToken?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleanSecret = sessionSecret?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return ResourceTokenSealer.openResourceStrict(
            sealedToken = cleanToken,
            sessionSecret = cleanSecret,
            expectedPeerId = expectedPeerId
        )
    }
}
