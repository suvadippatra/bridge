package com.omni.bridge.transport

import com.omni.bridge.SavedPeerRecord
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves transient radio identities (rotating BLE RPA MAC, Classic BR/EDR MAC,
 * Wi-Fi Direct MAC, IPv4/IPv6-mapped address, and Bridge `deviceId`) into a single
 * canonical peer key so devices never duplicate across discovery transports or split
 * between UDP and Wi-Fi Direct DNS-SD.
 */
class CanonicalPeerResolver {

    private val aliasToCanonical = ConcurrentHashMap<String, String>()

    fun registerAliases(
        canonicalDeviceId: String,
        btClassicMac: String = "",
        bleMac: String = "",
        wifiDirectMac: String = "",
        ipAddress: String = ""
    ) {
        val cleanCanonical = canonicalDeviceId.trim()
        if (cleanCanonical.isEmpty()) return
        aliasToCanonical[normalizeKey(cleanCanonical)] = cleanCanonical
        if (btClassicMac.isNotBlank()) aliasToCanonical[normalizeMac(btClassicMac)] = cleanCanonical
        if (bleMac.isNotBlank()) aliasToCanonical[normalizeMac(bleMac)] = cleanCanonical
        if (wifiDirectMac.isNotBlank()) aliasToCanonical[normalizeMac(wifiDirectMac)] = cleanCanonical
        val cleanIp = normalizeClientIp(ipAddress)
        if (cleanIp.isNotEmpty()) aliasToCanonical[ipKey(cleanIp)] = cleanCanonical
    }

    fun registerSavedPeers(savedPeers: List<SavedPeerRecord>) {
        savedPeers.forEach { rec ->
            registerAliases(
                canonicalDeviceId = rec.deviceId,
                btClassicMac = rec.btMac,
                bleMac = rec.knownBleMac,
                wifiDirectMac = rec.wifiDirectMac,
                ipAddress = rec.lastIp.orEmpty()
            )
        }
    }

    fun resolveCanonicalId(
        deviceId: String? = null,
        btMac: String? = null,
        bleMac: String? = null,
        wifiDirectMac: String? = null,
        ipAddress: String? = null
    ): String? {
        deviceId?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            aliasToCanonical[normalizeKey(raw)]?.let { return it }
            // Support short 6-char BLE beacon ID prefixes matching canonical `node-...` IDs
            if (raw.length in 5..12) {
                val lowerRaw = raw.lowercase()
                aliasToCanonical.entries.firstOrNull { (_, canonical) ->
                    val stripped = canonical.removePrefix("node-").lowercase()
                    stripped.startsWith(lowerRaw) || lowerRaw.startsWith(stripped.take(6))
                }?.value?.let { return it }
            }
        }
        btMac?.takeIf { it.isNotBlank() }?.let { aliasToCanonical[normalizeMac(it)]?.let { c -> return c } }
        bleMac?.takeIf { it.isNotBlank() }?.let { aliasToCanonical[normalizeMac(it)]?.let { c -> return c } }
        wifiDirectMac?.takeIf { it.isNotBlank() }?.let { aliasToCanonical[normalizeMac(it)]?.let { c -> return c } }
        ipAddress?.takeIf { it.isNotBlank() }?.let { rawIp ->
            val clean = normalizeClientIp(rawIp)
            if (clean.isNotEmpty()) aliasToCanonical[ipKey(clean)]?.let { return it }
        }
        return null
    }

    fun forgetPeer(canonicalDeviceId: String) {
        val clean = canonicalDeviceId.trim()
        if (clean.isEmpty()) return
        aliasToCanonical.entries.removeIf { it.value.equals(clean, ignoreCase = true) }
    }

    fun clear() {
        aliasToCanonical.clear()
    }

    companion object {
        private const val IPV6_MAPPED_V4_PREFIX = "::ffff:"

        /**
         * Normalizes Android dual-stack IP strings (strips `::ffff:` prefix, brackets, and `%zone`).
         */
        fun normalizeClientIp(raw: String?): String {
            var value = raw?.trim().orEmpty()
            if (value.isEmpty()) return ""
            if (value.startsWith("[") && value.endsWith("]") && value.length > 2) {
                value = value.substring(1, value.length - 1)
            }
            val zoneIdx = value.indexOf('%')
            if (zoneIdx >= 0) {
                value = value.substring(0, zoneIdx)
            }
            if (value.startsWith(IPV6_MAPPED_V4_PREFIX, ignoreCase = true)) {
                value = value.substring(IPV6_MAPPED_V4_PREFIX.length)
            }
            return value.trim()
        }

        private fun normalizeKey(id: String): String = "id:${id.lowercase()}"
        private fun normalizeMac(mac: String): String = "mac:${mac.trim().uppercase()}"
        private fun ipKey(ip: String): String = "ip:$ip"
    }
}
