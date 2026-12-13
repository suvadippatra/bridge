package com.omni.bridge.usb

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets

/**
 * Unified bidirectional wired USB link abstraction for both USB Host (AOA bulk endpoints)
 * and USB Accessory (`ParcelFileDescriptor`) roles so reversed OTG cables work identically.
 */
interface WiredUsbLink : Closeable {
    fun readChunk(buf: ByteArray): Int
    fun writeChunk(buf: ByteArray, length: Int)
}

enum class WiredUsbRoleMode {
    USB_ETHERNET_NCM,
    USB_HOST_AOA,
    USB_ACCESSORY_AOA,
    CHARGE_ONLY_OR_DISCONNECTED
}

data class WiredUsbDetectionResult(
    val mode: WiredUsbRoleMode,
    val ethernetInterfaceName: String? = null,
    val ethernetAddresses: List<String> = emptyList(),
    val hostDevice: UsbDevice? = null,
    val accessory: UsbAccessory? = null,
    val isChargeOnlyCable: Boolean = false
)

/**
 * Host-side Android Open Accessory (AOA v1/v2) link.
 * Executes vendor control transfers (`51` GET_PROTOCOL, `52` SEND_STRING, `53` START_ACCESSORY)
 * and claims Bulk IN/OUT endpoints once the peer enumerates in AOA mode (`0x2D00` / `0x2D01`).
 */
class WiredUsbHostLink(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val manufacturer: String = DEFAULT_MANUFACTURER,
    private val model: String = DEFAULT_MODEL,
    private val description: String = DEFAULT_DESCRIPTION,
    private val version: String = DEFAULT_VERSION,
    private val uri: String = DEFAULT_URI,
    private val serial: String = DEFAULT_SERIAL,
    private val transferTimeoutMs: Int = DEFAULT_TRANSFER_TIMEOUT_MS
) : WiredUsbLink {

    @Volatile
    private var connection: UsbDeviceConnection? = null

    @Volatile
    private var claimedInterface: UsbInterface? = null

    @Volatile
    private var bulkIn: UsbEndpoint? = null

    @Volatile
    private var bulkOut: UsbEndpoint? = null

    @Volatile
    private var closed: Boolean = false

    val isAoaEnumerated: Boolean
        get() = isAoaDevice(device)

    /**
     * Opens the USB device. If it is already in AOA mode (`0x2D00`/`0x2D01`), claims its bulk
     * interface and endpoints immediately. Otherwise negotiates AOA (`51`->`52`->`53`) and
     * returns `false` so the caller can await re-enumeration of the AOA device.
     */
    @Throws(IOException::class)
    fun openOrNegotiateAoa(): Boolean {
        val conn = usbManager.openDevice(device)
            ?: throw IOException("Unable to open USB device ${device.deviceName} (permission missing or detached)")

        if (isAoaDevice(device)) {
            if (!claimAoaBulkEndpoints(conn)) {
                conn.close()
                throw IOException("Failed to claim AOA Bulk IN/OUT endpoints on ${device.deviceName}")
            }
            connection = conn
            return true
        }

        val protocolVersion = queryAoaProtocol(conn)
        if (protocolVersion < 1) {
            conn.close()
            throw IOException("Peer USB device ${device.deviceName} does not support AOA (protocol=$protocolVersion)")
        }

        sendAoaString(conn, AOA_STRING_MANUFACTURER, manufacturer)
        sendAoaString(conn, AOA_STRING_MODEL, model)
        sendAoaString(conn, AOA_STRING_DESCRIPTION, description)
        sendAoaString(conn, AOA_STRING_VERSION, version)
        sendAoaString(conn, AOA_STRING_URI, uri)
        sendAoaString(conn, AOA_STRING_SERIAL, serial)

        val startRc = conn.controlTransfer(
            USB_DIR_OUT_VENDOR,
            AOA_START_ACCESSORY,
            0,
            0,
            null,
            0,
            transferTimeoutMs
        )
        conn.close()
        if (startRc < 0) {
            throw IOException("AOA_START_ACCESSORY (53) failed with rc=$startRc")
        }
        return false
    }

    private fun queryAoaProtocol(conn: UsbDeviceConnection): Int {
        val buf = ByteArray(2)
        val rc = conn.controlTransfer(
            USB_DIR_IN_VENDOR,
            AOA_GET_PROTOCOL,
            0,
            0,
            buf,
            buf.size,
            transferTimeoutMs
        )
        if (rc < 2) return -1
        return (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
    }

    private fun sendAoaString(conn: UsbDeviceConnection, index: Int, value: String) {
        val bytes = (value + "\u0000").toByteArray(StandardCharsets.UTF_8)
        val rc = conn.controlTransfer(
            USB_DIR_OUT_VENDOR,
            AOA_SEND_STRING,
            0,
            index,
            bytes,
            bytes.size,
            transferTimeoutMs
        )
        if (rc < 0) {
            throw IOException("AOA_SEND_STRING (52, index=$index) failed with rc=$rc")
        }
    }

    private fun claimAoaBulkEndpoints(conn: UsbDeviceConnection): Boolean {
        for (ifaceIdx in 0 until device.interfaceCount) {
            val iface = device.getInterface(ifaceIdx)
            var foundIn: UsbEndpoint? = null
            var foundOut: UsbEndpoint? = null
            for (epIdx in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(epIdx)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && foundIn == null) {
                        foundIn = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_OUT && foundOut == null) {
                        foundOut = ep
                    }
                }
            }
            if (foundIn != null && foundOut != null && conn.claimInterface(iface, true)) {
                claimedInterface = iface
                bulkIn = foundIn
                bulkOut = foundOut
                return true
            }
        }
        return false
    }

    override fun readChunk(buf: ByteArray): Int {
        if (closed) throw IOException("WiredUsbHostLink is closed")
        val conn = connection ?: throw IOException("WiredUsbHostLink not open")
        val epIn = bulkIn ?: throw IOException("Bulk IN endpoint not claimed")
        if (buf.isEmpty()) return 0
        val read = conn.bulkTransfer(epIn, buf, buf.size, transferTimeoutMs)
        if (read < 0) {
            throw IOException("USB bulkTransfer IN failed (rc=$read)")
        }
        return read
    }

    override fun writeChunk(buf: ByteArray, length: Int) {
        if (closed) throw IOException("WiredUsbHostLink is closed")
        if (length <= 0) return
        require(length <= buf.size) { "length ($length) exceeds buffer size (${buf.size})" }
        val conn = connection ?: throw IOException("WiredUsbHostLink not open")
        val epOut = bulkOut ?: throw IOException("Bulk OUT endpoint not claimed")

        var offset = 0
        while (offset < length) {
            val chunkLen = length - offset
            val slice = if (offset == 0) buf else buf.copyOfRange(offset, offset + chunkLen)
            val written = conn.bulkTransfer(epOut, slice, chunkLen, transferTimeoutMs)
            if (written <= 0) {
                throw IOException("USB bulkTransfer OUT failed at offset=$offset (rc=$written)")
            }
            offset += written
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val conn = connection
        val iface = claimedInterface
        connection = null
        claimedInterface = null
        bulkIn = null
        bulkOut = null
        if (conn != null) {
            if (iface != null) {
                runCatching { conn.releaseInterface(iface) }
            }
            runCatching { conn.close() }
        }
    }

    companion object {
        const val GOOGLE_AOA_VENDOR_ID = 0x18D1
        const val AOA_PRODUCT_ID_NO_ADB = 0x2D00
        const val AOA_PRODUCT_ID_ADB = 0x2D01

        const val AOA_GET_PROTOCOL = 51
        const val AOA_SEND_STRING = 52
        const val AOA_START_ACCESSORY = 53

        private const val AOA_STRING_MANUFACTURER = 0
        private const val AOA_STRING_MODEL = 1
        private const val AOA_STRING_DESCRIPTION = 2
        private const val AOA_STRING_VERSION = 3
        private const val AOA_STRING_URI = 4
        private const val AOA_STRING_SERIAL = 5

        private const val USB_DIR_IN_VENDOR = UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR
        private const val USB_DIR_OUT_VENDOR = UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR

        const val DEFAULT_MANUFACTURER = "Bridge"
        const val DEFAULT_MODEL = "Bridge-AOA-Link"
        const val DEFAULT_DESCRIPTION = "Bridge High-Speed USB Link"
        const val DEFAULT_VERSION = "1.0"
        const val DEFAULT_URI = "https://bridge.local"
        const val DEFAULT_SERIAL = "SB-AOA-1"
        private const val DEFAULT_TRANSFER_TIMEOUT_MS = 5_000

        fun isAoaDevice(device: UsbDevice): Boolean {
            return device.vendorId == GOOGLE_AOA_VENDOR_ID &&
                (device.productId == AOA_PRODUCT_ID_NO_ADB || device.productId == AOA_PRODUCT_ID_ADB)
        }
    }
}

/**
 * Accessory-side Android Open Accessory (AOA) link backed by [ParcelFileDescriptor] streams.
 */
class WiredUsbAccessoryLink(
    private val pfd: ParcelFileDescriptor
) : WiredUsbLink {

    constructor(usbManager: UsbManager, accessory: UsbAccessory) : this(
        usbManager.openAccessory(accessory)
            ?: throw IOException("Unable to open USB accessory ${accessory.model}")
    )

    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)

    @Volatile
    private var closed = false

    override fun readChunk(buf: ByteArray): Int {
        if (closed) throw IOException("WiredUsbAccessoryLink is closed")
        if (buf.isEmpty()) return 0
        return input.read(buf)
    }

    override fun writeChunk(buf: ByteArray, length: Int) {
        if (closed) throw IOException("WiredUsbAccessoryLink is closed")
        if (length <= 0) return
        require(length <= buf.size) { "length ($length) exceeds buffer size (${buf.size})" }
        output.write(buf, 0, length)
        output.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { pfd.close() }
    }
}

/**
 * Detects whether the active wired USB connection is:
 * 1. USB NCM / RNDIS Ethernet (`TRANSPORT_ETHERNET` on `usb*`, `rndis*`, or `ncm*`),
 * 2. USB Accessory (AOA device role),
 * 3. USB Host (AOA host role), or
 * 4. A charge-only / data-blocked cable (`isChargeOnlyCable`).
 */
class WiredUsbRoleAdapter(private val context: Context) {

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    fun detectRole(intent: Intent? = null): WiredUsbDetectionResult {
        val ethMatch = findUsbEthernetInterface()
        if (ethMatch != null) {
            return WiredUsbDetectionResult(
                mode = WiredUsbRoleMode.USB_ETHERNET_NCM,
                ethernetInterfaceName = ethMatch.first,
                ethernetAddresses = ethMatch.second,
                isChargeOnlyCable = false
            )
        }

        val accessory = extractAccessoryFromIntent(intent) ?: usbManager?.accessoryList?.firstOrNull()
        if (accessory != null) {
            return WiredUsbDetectionResult(
                mode = WiredUsbRoleMode.USB_ACCESSORY_AOA,
                accessory = accessory,
                isChargeOnlyCable = false
            )
        }

        val hostDevice = extractDeviceFromIntent(intent)
            ?: usbManager?.deviceList?.values?.firstOrNull { WiredUsbHostLink.isAoaDevice(it) }
            ?: usbManager?.deviceList?.values?.firstOrNull()
        if (hostDevice != null) {
            return WiredUsbDetectionResult(
                mode = WiredUsbRoleMode.USB_HOST_AOA,
                hostDevice = hostDevice,
                isChargeOnlyCable = false
            )
        }

        return WiredUsbDetectionResult(
            mode = WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED,
            isChargeOnlyCable = isChargeOnlyCable()
        )
    }

    /**
     * Opens a [WiredUsbLink] transparently for whichever USB role (Accessory or Host) is active.
     * Returns `null` if USB NCM Ethernet is active (use TCP sockets) or no USB AOA role is ready.
     */
    @Throws(IOException::class)
    fun openUsbLink(intent: Intent? = null): WiredUsbLink? {
        val detection = detectRole(intent)
        return when (detection.mode) {
            WiredUsbRoleMode.USB_ACCESSORY_AOA -> {
                val manager = usbManager ?: return null
                val accessory = detection.accessory ?: return null
                WiredUsbAccessoryLink(manager, accessory)
            }
            WiredUsbRoleMode.USB_HOST_AOA -> {
                val manager = usbManager ?: return null
                val device = detection.hostDevice ?: return null
                val hostLink = WiredUsbHostLink(manager, device)
                val ready = hostLink.openOrNegotiateAoa()
                if (ready) hostLink else null
            }
            else -> null
        }
    }

    /**
     * Returns `true` when the device is receiving USB power (`BATTERY_PLUGGED_USB`) or reports
     * `USB_STATE connected=true && configured=false`, while no USB data role (Host, Accessory,
     * or `usb*`/`rndis*`/`ncm*` Ethernet) is active.
     */
    fun isChargeOnlyCable(): Boolean {
        if (findUsbEthernetInterface() != null) return false
        if (!usbManager?.accessoryList.isNullOrEmpty()) return false
        if (!usbManager?.deviceList.isNullOrEmpty()) return false

        val usbStateIntent = runCatching {
            context.registerReceiver(null, IntentFilter(ACTION_USB_STATE))
        }.getOrNull()
        if (usbStateIntent != null) {
            val connected = usbStateIntent.getBooleanExtra(USB_CONNECTED, false)
            val configured = usbStateIntent.getBooleanExtra(USB_CONFIGURED, false)
            if (connected && !configured) {
                return true
            }
        }

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false

        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
    }

    private fun findUsbEthernetInterface(): Pair<String, List<String>>? {
        val cm = connectivityManager
        if (cm != null) {
            @Suppress("DEPRECATION")
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
                val lp = cm.getLinkProperties(network) ?: continue
                val ifName = lp.interfaceName ?: continue
                if (isUsbNetworkInterfaceName(ifName)) {
                    val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
                    return ifName to addrs
                }
            }
        }

        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            if (!nif.isUp || nif.isLoopback) continue
            if (isUsbNetworkInterfaceName(nif.name)) {
                val addrs = nif.inetAddresses.toList().mapNotNull { it.hostAddress }
                return nif.name to addrs
            }
        }
        return null
    }

    private fun isUsbNetworkInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("usb") || lower.startsWith("rndis") || lower.startsWith("ncm")
    }

    @Suppress("DEPRECATION")
    private fun extractAccessoryFromIntent(intent: Intent?): UsbAccessory? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractDeviceFromIntent(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
        private const val USB_CONNECTED = "connected"
        private const val USB_CONFIGURED = "configured"
    }
}
