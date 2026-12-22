package com.omni.bridge.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

data class PinnedPeerSecurityRecord(
    val peerId: String,
    val peerName: String,
    val certFingerprintSha256: String,
    val isManuallyVerified: Boolean = false,
    val pinnedAtMs: Long = System.currentTimeMillis(),
    val securityVersion: Int = DeviceTlsKeystore.SECURITY_VERSION_V2
)

data class SecurityTrustUiState(
    val localCertFingerprintSha256: String = "",
    val isHardwareKeystoreBacked: Boolean = false,
    val pinnedPeers: Map<String, PinnedPeerSecurityRecord> = emptyMap(),
    val mitmAlertPeerId: String? = null,
    val mitmAlertPeerName: String? = null,
    val mitmAlertExpectedFp: String = "",
    val mitmAlertObservedFp: String = "",
    val keyResetNotice: Boolean = false
)

/**
 * Hardware-backed AndroidKeyStore ECDSA P-256 identity, pure-DER X.509 v3 self-signed certificate
 * with BasicConstraints/KeyUsage/EKU/SAN extensions, direct AndroidKeyStore [X509ExtendedKeyManager]
 * mutual TLS (`SSLContext`) factory, and strict Certificate Pinning / MITM Key-Change Guard.
 */
class DeviceTlsKeystore(
    context: Context,
    private val localDeviceIdProvider: (() -> String)? = null,
    private val peerSecurityVersionProvider: ((String) -> Int)? = null
) {
    private val prefs = TinkEncryptedPrefs(
        context = context.applicationContext,
        prefsName = PREFS_NAME,
        legacyPlaintextPrefsName = LEGACY_PREFS_NAME
    )
    private val pinnedMap = ConcurrentHashMap<String, PinnedPeerSecurityRecord>()

    private val _state = MutableStateFlow(SecurityTrustUiState(keyResetNotice = prefs.keyResetNotice))
    val state: StateFlow<SecurityTrustUiState> = _state.asStateFlow()

    val keyResetNotice: Boolean
        get() = prefs.keyResetNotice

    @Volatile
    private var pairingWindowExpiresAtMs: Long = 0L

    @Volatile
    private var cachedCert: X509Certificate? = null

    @Volatile
    private var cachedPrivateKey: PrivateKey? = null

    @Volatile
    private var hardwareBacked: Boolean = false

    init {
        loadPinnedRecords()
        ensureIdentityReady()
    }

    fun getLocalCertFingerprintHex(): String {
        ensureIdentityReady()
        return _state.value.localCertFingerprintSha256
    }

    fun getLocalCertificate(): X509Certificate? {
        ensureIdentityReady()
        return cachedCert
    }

    fun beginPairingWindow(durationMs: Long = DEFAULT_PAIRING_WINDOW_MS) {
        val candidateExpiry = System.currentTimeMillis() + durationMs.coerceAtLeast(0L)
        if (candidateExpiry > pairingWindowExpiresAtMs) {
            pairingWindowExpiresAtMs = candidateExpiry
        }
    }

    fun endPairingWindow() {
        pairingWindowExpiresAtMs = 0L
    }

    fun isPairingWindowActive(): Boolean =
        System.currentTimeMillis() < pairingWindowExpiresAtMs

    fun dismissKeyResetNotice() {
        prefs.clearKeyResetNotice()
        _state.update { it.copy(keyResetNotice = false) }
    }

    /**
     * Builds a mutual TLS `SSLContext` directly backed by the non-exportable AndroidKeyStore
     * private key via [AndroidKeyStoreKeyManager], paired with [PinnedDeviceTrustManager].
     *
     * Outside active pairing windows, [strictPinningProvider] evaluates dynamically on each
     * handshake so long-lived server sockets never get stuck with a stale boolean snapshot.
     * When [allowUnpinnedPreAuthInbound] is true, unpinned valid self-signed peers may complete
     * TLS ONLY into the transport's quarantined pre-auth state (pairing packets only) — pinned
     * peer fingerprint mismatches are still rejected unconditionally as MITM attempts.
     */
    fun buildMutualTlsContext(
        expectedPeerId: String? = null,
        strictPinning: Boolean? = null,
        strictPinningProvider: (() -> Boolean)? = null,
        allowUnpinnedPreAuthInbound: Boolean = false
    ): SSLContext? {
        ensureIdentityReady()
        val cert = cachedCert ?: return null
        val priv = cachedPrivateKey ?: return null
        val effectiveStrictProvider: () -> Boolean = strictPinningProvider
            ?: if (strictPinning != null) {
                { strictPinning }
            } else {
                { !isPairingWindowActive() }
            }
        return runCatching {
            val km = AndroidKeyStoreKeyManager(
                alias = KEY_ALIAS,
                certChain = arrayOf(cert),
                privateKey = priv
            )
            val tm = PinnedDeviceTrustManager(
                keystore = this,
                expectedPeerId = expectedPeerId?.trim()?.takeIf { it.isNotEmpty() },
                strictPinning = strictPinning ?: !isPairingWindowActive(),
                strictPinningProvider = effectiveStrictProvider,
                allowUnpinnedPreAuthInbound = allowUnpinnedPreAuthInbound
            )
            SSLContext.getInstance("TLS").apply {
                init(arrayOf(km), arrayOf(tm), SecureRandom())
            }
        }.getOrNull()
    }

    /**
     * Verifies or TOFU-pins a peer's SHA-256 certificate fingerprint.
     * Returns `true` if trusted (newly pinned or matches existing pin), or `false` if a MITM key-change occurred.
     */
    fun verifyOrPinPeerFingerprint(
        peerId: String,
        peerName: String,
        observedFingerprintSha256: String,
        securityVersion: Int = SECURITY_VERSION_V2
    ): Boolean {
        val cleanId = peerId.trim()
        val cleanFp = observedFingerprintSha256.trim().lowercase(Locale.US)
        if (cleanId.isEmpty() || cleanFp.length < 16) return false

        val existingKey = findPinnedKey(cleanId)
        val existing = existingKey?.let { pinnedMap[it] }
        if (existing != null && existingKey != null) {
            if (existing.certFingerprintSha256.equals(cleanFp, ignoreCase = true)) {
                if (securityVersion > existing.securityVersion) {
                    pinnedMap[existingKey] = existing.copy(securityVersion = securityVersion)
                    persistPinnedRecords()
                    publishState()
                }
                return true
            }
            _state.update {
                it.copy(
                    mitmAlertPeerId = existingKey,
                    mitmAlertPeerName = peerName.ifBlank { existing.peerName },
                    mitmAlertExpectedFp = existing.certFingerprintSha256,
                    mitmAlertObservedFp = cleanFp
                )
            }
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                category = com.omni.bridge.diagnostics.BugReportCategory.CONNECTION,
                feature = "DeviceTlsKeystore",
                summary = "Blocked TLS certificate mismatch (possible spoof/MITM)",
                detail = "securityVersion=$securityVersion expectedPrefix=${existing.certFingerprintSha256.take(8)} observedPrefix=${cleanFp.take(8)}"
            )
            return false
        }

        val record = PinnedPeerSecurityRecord(
            peerId = cleanId,
            peerName = peerName.ifBlank { cleanId },
            certFingerprintSha256 = cleanFp,
            isManuallyVerified = false,
            securityVersion = securityVersion
        )
        pinnedMap[cleanId] = record
        persistPinnedRecords()
        publishState()
        return true
    }

    private fun findPinnedKey(peerId: String): String? {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return null
        if (pinnedMap.containsKey(cleanId)) return cleanId
        return pinnedMap.keys.firstOrNull { it.equals(cleanId, ignoreCase = true) }
    }

    fun getPeerSecurityVersion(peerId: String): Int {
        findPinnedKey(peerId)?.let { pinnedMap[it] }?.let { return it.securityVersion }
        return peerSecurityVersionProvider?.invoke(peerId) ?: SECURITY_VERSION_V2
    }

    fun isLegacyV1Peer(peerId: String): Boolean =
        getPeerSecurityVersion(peerId) == SECURITY_VERSION_LEGACY_V1

    fun setPeerSecurityVersion(peerId: String, securityVersion: Int) {
        val key = findPinnedKey(peerId) ?: return
        val current = pinnedMap[key] ?: return
        if (current.securityVersion != securityVersion) {
            pinnedMap[key] = current.copy(securityVersion = securityVersion)
            persistPinnedRecords()
            publishState()
        }
    }

    fun markPeerManuallyVerified(peerId: String, verified: Boolean) {
        val key = findPinnedKey(peerId) ?: return
        val current = pinnedMap[key] ?: return
        pinnedMap[key] = current.copy(isManuallyVerified = verified)
        persistPinnedRecords()
        publishState()
    }

    fun acceptChangedPeerKey(peerId: String, peerName: String, newFingerprintSha256: String) {
        val cleanId = peerId.trim()
        val cleanFp = newFingerprintSha256.trim().lowercase(Locale.US)
        if (cleanId.isEmpty() || cleanFp.length < 16) return
        val targetKey = findPinnedKey(cleanId) ?: cleanId
        val record = PinnedPeerSecurityRecord(
            peerId = targetKey,
            peerName = peerName.ifBlank { targetKey },
            certFingerprintSha256 = cleanFp,
            isManuallyVerified = false
        )
        pinnedMap[targetKey] = record
        persistPinnedRecords()
        _state.update {
            it.copy(
                pinnedPeers = pinnedMap.toMap(),
                mitmAlertPeerId = if (it.mitmAlertPeerId?.equals(cleanId, ignoreCase = true) == true) null else it.mitmAlertPeerId,
                mitmAlertPeerName = if (it.mitmAlertPeerId?.equals(cleanId, ignoreCase = true) == true) null else it.mitmAlertPeerName
            )
        }
    }

    fun dismissMitmAlert() {
        _state.update {
            it.copy(
                mitmAlertPeerId = null,
                mitmAlertPeerName = null,
                mitmAlertExpectedFp = "",
                mitmAlertObservedFp = ""
            )
        }
    }

    fun getPinnedRecord(peerId: String): PinnedPeerSecurityRecord? = findPinnedKey(peerId)?.let { pinnedMap[it] }

    fun removePinnedPeer(peerId: String) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        val removed = pinnedMap.remove(cleanId)
        val extraKeys = pinnedMap.keys.filter { it.equals(cleanId, ignoreCase = true) }
        extraKeys.forEach { pinnedMap.remove(it) }
        if (removed != null || extraKeys.isNotEmpty()) {
            persistPinnedRecords()
        }
        _state.update {
            it.copy(
                pinnedPeers = pinnedMap.toMap(),
                mitmAlertPeerId = if (it.mitmAlertPeerId?.equals(cleanId, ignoreCase = true) == true) null else it.mitmAlertPeerId,
                mitmAlertPeerName = if (it.mitmAlertPeerId?.equals(cleanId, ignoreCase = true) == true) null else it.mitmAlertPeerName
            )
        }
    }

    private fun ensureIdentityReady() {
        if (cachedCert != null && cachedPrivateKey != null) return
        synchronized(this) {
            if (cachedCert != null && cachedPrivateKey != null) return
            val subjectCn = resolveStableSubjectCn()
            val pair = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                loadOrGenerateAndroidKeystorePair() ?: loadOrGeneratePersistedSoftwareEcPair()
            } else {
                // Android 8/9 Keymaster 3.0 EC keys frequently fail inside Conscrypt SSLServerSocket
                // ECDHE-ECDSA handshakes with Android 14/15 TLS peers; use a persisted app-private software EC keypair.
                loadOrGeneratePersistedSoftwareEcPair()
            }
            val cert = loadSavedCertIfMatching(pair.public, subjectCn) ?: run {
                val created = Asn1DerCertBuilder.buildSelfSignedEcCert(
                    subjectCn = subjectCn,
                    keyPair = pair
                )
                prefs.edit()
                    .putString(KEY_CACHED_CERT_B64, Base64.encodeToString(created.encoded, Base64.NO_WRAP))
                    .apply()
                created
            }
            cachedPrivateKey = pair.private
            cachedCert = cert
            val fp = sha256Hex(cert.encoded)
            _state.update {
                it.copy(
                    localCertFingerprintSha256 = fp,
                    isHardwareKeystoreBacked = hardwareBacked,
                    pinnedPeers = pinnedMap.toMap(),
                    keyResetNotice = prefs.keyResetNotice
                )
            }
        }
    }

    private fun resolveStableSubjectCn(): String {
        val saved = prefs.getString(KEY_LOCAL_CERT_CN, null)?.trim()
        if (!saved.isNullOrBlank() && !saved.equals(LEGACY_GENERIC_CN, ignoreCase = true)) {
            return saved
        }
        val supplied = localDeviceIdProvider?.invoke()
            ?.trim()
            ?.replace(Regex("[^a-zA-Z0-9._-]"), "")
            ?.take(48)
            .orEmpty()
        val cn = if (supplied.length >= 4) {
            supplied
        } else {
            val rnd = ByteArray(6).also { SecureRandom().nextBytes(it) }
            "node-${rnd.joinToString("") { "%02x".format(it) }}"
        }
        prefs.edit().putString(KEY_LOCAL_CERT_CN, cn).apply()
        return cn
    }

    private fun loadOrGenerateAndroidKeystorePair(): KeyPair? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                val entry = ks.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
                if (entry != null) {
                    hardwareBacked = checkIsInsideSecureHardware(entry.privateKey)
                    return KeyPair(entry.certificate.publicKey, entry.privateKey)
                }
            }
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512
                )
                .build()
            kpg.initialize(spec)
            val pair = kpg.generateKeyPair()
            hardwareBacked = checkIsInsideSecureHardware(pair.private)
            pair
        }.getOrNull()
    }

    private fun checkIsInsideSecureHardware(privateKey: PrivateKey): Boolean {
        return runCatching {
            val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE)
            val keyInfo = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                @Suppress("DEPRECATION")
                keyInfo.isInsideSecureHardware
            }
        }.getOrDefault(false)
    }

    private fun loadOrGeneratePersistedSoftwareEcPair(): KeyPair {
        hardwareBacked = false
        val savedPrivB64 = prefs.getString(KEY_SW_PRIV_PKCS8_B64, null)
        val savedPubB64 = prefs.getString(KEY_SW_PUB_X509_B64, null)
        if (!savedPrivB64.isNullOrBlank() && !savedPubB64.isNullOrBlank()) {
            val loaded = runCatching {
                val kf = KeyFactory.getInstance("EC")
                val priv = kf.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(Base64.decode(savedPrivB64, Base64.NO_WRAP)))
                val pub = kf.generatePublic(java.security.spec.X509EncodedKeySpec(Base64.decode(savedPubB64, Base64.NO_WRAP)))
                KeyPair(pub, priv)
            }.getOrNull()
            if (loaded != null) return loaded
        }
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val fresh = kpg.generateKeyPair()
        runCatching {
            prefs.edit()
                .putString(KEY_SW_PRIV_PKCS8_B64, Base64.encodeToString(fresh.private.encoded, Base64.NO_WRAP))
                .putString(KEY_SW_PUB_X509_B64, Base64.encodeToString(fresh.public.encoded, Base64.NO_WRAP))
                .apply()
        }
        return fresh
    }

    private fun loadSavedCertIfMatching(publicKey: PublicKey, expectedCn: String): X509Certificate? {
        val b64 = prefs.getString(KEY_CACHED_CERT_B64, null) ?: return null
        return runCatching {
            val der = Base64.decode(b64, Base64.DEFAULT)
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            cert.verify(publicKey)
            val cn = extractCommonName(cert)
            val keyUsageBits = cert.keyUsage
            val hasCompliantEcKeyUsage = keyUsageBits != null && keyUsageBits.size > 2 && keyUsageBits[0] && !keyUsageBits[2]
            val hasExtensions = cert.version >= 3 && (
                cert.nonCriticalExtensionOIDs?.isNotEmpty() == true ||
                    cert.criticalExtensionOIDs?.isNotEmpty() == true
                )
            if (cert.publicKey.encoded.contentEquals(publicKey.encoded) &&
                cn.equals(expectedCn, ignoreCase = true) &&
                hasExtensions &&
                hasCompliantEcKeyUsage
            ) {
                cert
            } else {
                null
            }
        }.getOrNull()
    }

    private fun loadPinnedRecords() {
        val raw = prefs.getStringSet(KEY_PINNED_PEERS, mutableSetOf<String>()).orEmpty()
        raw.forEach { line ->
            val parts = line.split("|")
            if (parts.size >= 4) {
                val rec = PinnedPeerSecurityRecord(
                    peerId = parts[0],
                    peerName = parts[1],
                    certFingerprintSha256 = parts[2],
                    isManuallyVerified = parts[3] == "1",
                    pinnedAtMs = parts.getOrNull(4)?.toLongOrNull() ?: System.currentTimeMillis(),
                    securityVersion = parts.getOrNull(5)?.toIntOrNull() ?: SECURITY_VERSION_LEGACY_V1
                )
                pinnedMap[rec.peerId] = rec
            }
        }
    }

    private fun persistPinnedRecords() {
        val encoded = pinnedMap.values.map { r ->
            val safeName = r.peerName.replace("|", " ")
            "${r.peerId}|$safeName|${r.certFingerprintSha256}|${if (r.isManuallyVerified) "1" else "0"}|${r.pinnedAtMs}|${r.securityVersion}"
        }.toSet()
        prefs.edit().putStringSet(KEY_PINNED_PEERS, encoded).apply()
    }

    private fun publishState() {
        _state.update { it.copy(pinnedPeers = pinnedMap.toMap()) }
    }

    /**
     * Exposes a non-exportable AndroidKeyStore [PrivateKey] and self-signed [X509Certificate]
     * directly to JSSE/Conscrypt without copying the key into a software `KeyStore`.
     */
    private class AndroidKeyStoreKeyManager(
        private val alias: String,
        private val certChain: Array<X509Certificate>,
        private val privateKey: PrivateKey
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String = alias

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String = alias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String = alias

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String = alias

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) certChain.copyOf() else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) privateKey else null
    }

    /**
     * Enforces X.509 validity dates, cryptographic self-signature verification, and SHA-256
     * fingerprint pinning with MITM key-change detection.
     */
    class PinnedDeviceTrustManager(
        private val keystore: DeviceTlsKeystore,
        private val expectedPeerId: String? = null,
        private val strictPinning: Boolean = true,
        private val strictPinningProvider: (() -> Boolean)? = null,
        private val allowUnpinnedPreAuthInbound: Boolean = false
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            verifyLeaf(chain, isClientAuth = true)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            verifyLeaf(chain, isClientAuth = false)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun verifyLeaf(chain: Array<out X509Certificate>?, isClientAuth: Boolean) {
            val leaf = chain?.firstOrNull()
                ?: throw CertificateException("Empty peer certificate chain")

            // 1. Enforce certificate validity period with ±7 days max offline clock skew
            val nowMs = System.currentTimeMillis()
            if (leaf.notBefore.time > leaf.notAfter.time) {
                throw CertificateException("Peer certificate has invalid validity range (notBefore > notAfter)")
            }
            try {
                leaf.checkValidity(Date(nowMs))
            } catch (e: Exception) {
                val withinSkew =
                    nowMs + MAX_CLOCK_SKEW_MS >= leaf.notBefore.time &&
                        nowMs - MAX_CLOCK_SKEW_MS <= leaf.notAfter.time
                if (!withinSkew) {
                    throw CertificateException(
                        "Peer certificate validity outside ±7 day offline clock skew window: ${e.message}",
                        e
                    )
                }
                android.util.Log.w(
                    "DeviceTlsKeystore",
                    "Peer certificate outside local clock window but within ±7 day skew: ${e.message}"
                )
            }

            // 2. Verify cryptographic self-signature on the leaf certificate
            try {
                leaf.verify(leaf.publicKey)
            } catch (e: Exception) {
                throw CertificateException("Peer certificate signature verification failed", e)
            }

            val fp = sha256Hex(leaf.encoded)
            val extractedCn = extractCommonName(leaf)
            val pinnedPeers = keystore.state.value.pinnedPeers
            val effectiveStrict = strictPinningProvider?.invoke() ?: strictPinning

            // 3. Expected peer ID pinning check (strongest binding)
            if (!expectedPeerId.isNullOrBlank()) {
                val existing = pinnedPeers[expectedPeerId]
                if (existing != null) {
                    if (!existing.certFingerprintSha256.equals(fp, ignoreCase = true)) {
                        keystore.verifyOrPinPeerFingerprint(expectedPeerId, existing.peerName, fp)
                        throw CertificateException("MITM key mismatch for pinned peer $expectedPeerId")
                    }
                    return
                }
                val isLegacyV1 = keystore.peerSecurityVersionProvider?.invoke(expectedPeerId) == SECURITY_VERSION_LEGACY_V1
                if (effectiveStrict && !isLegacyV1) {
                    throw CertificateException("Untrusted unpinned peer $expectedPeerId")
                }
                val pinVersion = if (isLegacyV1) {
                    android.util.Log.w("DeviceTlsKeystore", "Allowing legacy v1 migration TOFU pin for $expectedPeerId")
                    SECURITY_VERSION_LEGACY_V1
                } else {
                    SECURITY_VERSION_V2
                }
                keystore.verifyOrPinPeerFingerprint(
                    peerId = expectedPeerId,
                    peerName = extractedCn.ifBlank { expectedPeerId },
                    observedFingerprintSha256 = fp,
                    securityVersion = pinVersion
                )
                return
            }

            // 4. Match against existing pinned peers by fingerprint or certificate CN
            val pinnedByFp = pinnedPeers.values.firstOrNull {
                it.certFingerprintSha256.equals(fp, ignoreCase = true)
            }
            if (pinnedByFp != null) return

            val pinnedByIdentity = if (extractedCn.isNotBlank() && !extractedCn.equals(LEGACY_GENERIC_CN, ignoreCase = true)) {
                pinnedPeers[extractedCn] ?: pinnedPeers.values.firstOrNull {
                    it.peerName.equals(extractedCn, ignoreCase = true)
                }
            } else {
                null
            }

            if (pinnedByIdentity != null) {
                keystore.verifyOrPinPeerFingerprint(pinnedByIdentity.peerId, pinnedByIdentity.peerName, fp)
                throw CertificateException("MITM certificate key change detected for ${pinnedByIdentity.peerId}")
            }

            // Allow unpinned inbound peers ONLY into quarantined pre-auth state (pairing packets only).
            // Do NOT pin here — TransportPairingAndQrCoordinator pins after user Accept or valid HMAC.
            if (isClientAuth && allowUnpinnedPreAuthInbound) {
                return
            }

            if (effectiveStrict) {
                throw CertificateException("Unpinned peer certificate rejected: ${fp.take(16)}")
            }

            // 5. TOFU-pin valid peer with unique device CN on first connection inside active pairing window
            if (extractedCn.isNotBlank() && !extractedCn.equals(LEGACY_GENERIC_CN, ignoreCase = true)) {
                keystore.verifyOrPinPeerFingerprint(extractedCn, extractedCn, fp)
            }
        }
    }

    companion object {
        const val SECURITY_VERSION_LEGACY_V1 = 1
        const val SECURITY_VERSION_V2 = 2
        const val DEFAULT_PAIRING_WINDOW_MS = 120_000L
        const val MAX_CLOCK_SKEW_MS = 7L * 86_400_000L

        private const val PREFS_NAME = "bridge_mtls_trust_store_enc"
        private const val LEGACY_PREFS_NAME = "bridge_mtls_trust_store"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "bridge_mtls_device_key_v2"
        private const val KEY_LOCAL_CERT_CN = "local_cert_subject_cn_v1"
        private const val KEY_CACHED_CERT_B64 = "cached_x509_cert_b64_v3"
        private const val KEY_SW_PRIV_PKCS8_B64 = "cached_sw_ec_priv_pkcs8_v1"
        private const val KEY_SW_PUB_X509_B64 = "cached_sw_ec_pub_x509_v1"
        private const val KEY_PINNED_PEERS = "pinned_peers_v1"
        private const val LEGACY_GENERIC_CN = "Bridge-Node"

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun extractCommonName(cert: X509Certificate): String {
            val dn = cert.subjectX500Principal?.name.orEmpty()
            val cnPart = dn.split(",")
                .map { it.trim() }
                .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
                ?.substring(3)
                ?.trim()
            return cnPart.orEmpty()
        }
    }
}

/**
 * Pure-Kotlin ASN.1 DER X.509 v3 self-signed certificate builder for ECDSA P-256 (`SHA256withECDSA`).
 * Emits standard v3 Extensions: BasicConstraints (CA:FALSE), KeyUsage, ExtendedKeyUsage, and SAN.
 * Zero BouncyCastle dependency.
 */
object Asn1DerCertBuilder {
    private val OID_ECDSA_SHA256 = byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    // X.509 v3 Extension OIDs
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13) // 2.5.29.19
    private val OID_KEY_USAGE = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x0F)         // 2.5.29.15
    private val OID_EXT_KEY_USAGE = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x25)     // 2.5.29.37
    private val OID_SUBJECT_ALT_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11)  // 2.5.29.17

    // EKU OIDs: id-kp-serverAuth (1.3.6.1.5.5.7.3.1), id-kp-clientAuth (1.3.6.1.5.5.7.3.2)
    private val OID_SERVER_AUTH = byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
    private val OID_CLIENT_AUTH = byteArrayOf(0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)

    fun buildSelfSignedEcCert(subjectCn: String, keyPair: KeyPair, validityDays: Long = 10950L): X509Certificate {
        val now = Date()
        // Backdate NotBefore by 365 days so offline tablets with skewed clocks are never rejected by strict JSSE stacks
        val notBefore = Date(now.time - 365L * 86_400_000L)
        val notAfter = Date(now.time + validityDays * 86_400_000L)
        val serial = BigInteger(63, SecureRandom()).abs().max(BigInteger.ONE)

        val versionTag = derExplicit(0, derInteger(BigInteger.valueOf(2))) // v3 = 2
        val serialDer = derInteger(serial)
        val sigAlgDer = derSequence(OID_ECDSA_SHA256)
        val nameDer = derName(subjectCn)
        val validityDer = derSequence(derTime(notBefore), derTime(notAfter))
        val spkiDer = keyPair.public.encoded
        val extensionsDer = derExplicit(3, buildV3Extensions(subjectCn))

        val tbsCert = derSequence(
            versionTag,
            serialDer,
            sigAlgDer,
            nameDer,
            validityDer,
            nameDer,
            spkiDer,
            extensionsDer
        )

        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(tbsCert)
        }.sign()

        val fullCertDer = derSequence(
            tbsCert,
            sigAlgDer,
            derBitString(sig)
        )
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun buildV3Extensions(subjectCn: String): ByteArray {
        // BasicConstraints: critical=TRUE, CA=FALSE (empty SEQUENCE)
        val basicConstraints = derExtension(
            oid = OID_BASIC_CONSTRAINTS,
            critical = true,
            valueDer = derSequence()
        )
        // RFC 5480 §3: For ECDSA P-256 keys, KeyUsage MUST set digitalSignature (bit 0 = 0x80, unused bits = 7) without keyEncipherment
        val keyUsageBitString = derTag(0x03, byteArrayOf(0x07, 0x80.toByte()))
        val keyUsage = derExtension(
            oid = OID_KEY_USAGE,
            critical = true,
            valueDer = keyUsageBitString
        )
        // ExtendedKeyUsage: serverAuth + clientAuth
        val extKeyUsage = derExtension(
            oid = OID_EXT_KEY_USAGE,
            critical = false,
            valueDer = derSequence(OID_SERVER_AUTH, OID_CLIENT_AUTH)
        )
        // SubjectAlternativeName: dNSName(subjectCn), dNSName("bridge.local"), iPAddress(127.0.0.1)
        val sanParts = mutableListOf<ByteArray>()
        val safeDns = subjectCn.replace(Regex("[^a-zA-Z0-9.-]"), "-").trim('-').ifBlank { "bridge-node" }
        sanParts.add(derTag(0x82, safeDns.toByteArray(Charsets.US_ASCII)))
        sanParts.add(derTag(0x82, "bridge.local".toByteArray(Charsets.US_ASCII)))
        sanParts.add(derTag(0x87, byteArrayOf(127, 0, 0, 1)))
        val san = derExtension(
            oid = OID_SUBJECT_ALT_NAME,
            critical = false,
            valueDer = derSequence(*sanParts.toTypedArray())
        )
        return derSequence(basicConstraints, keyUsage, extKeyUsage, san)
    }

    private fun derExtension(oid: ByteArray, critical: Boolean, valueDer: ByteArray): ByteArray {
        val octets = derTag(0x04, valueDer)
        return if (critical) {
            derSequence(oid, derTag(0x01, byteArrayOf(0xFF.toByte())), octets)
        } else {
            derSequence(oid, octets)
        }
    }

    private fun derName(cn: String): ByteArray {
        val utf8 = derTag(0x0C, cn.toByteArray(Charsets.UTF_8))
        val atv = derSequence(OID_COMMON_NAME, utf8)
        val rdn = derTag(0x31, atv)
        return derSequence(rdn)
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = java.util.Calendar.getInstance(utc).apply { time = date }
        val year = cal.get(java.util.Calendar.YEAR)
        // RFC 5280 §4.1.2.5: dates through 2049 MUST use UTCTime (0x17); dates in 2050 or later MUST use GeneralizedTime (0x18).
        return if (year >= 2050) {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = 0x00
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        return derTag(0x03, out)
    }

    private fun derExplicit(tagNum: Int, inner: ByteArray): ByteArray = derTag(0xA0 or tagNum, inner)

    private fun derSequence(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return derTag(0x30, body.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65536 -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
