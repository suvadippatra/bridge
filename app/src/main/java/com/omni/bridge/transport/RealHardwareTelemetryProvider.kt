package com.omni.bridge.transport

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager
import com.omni.bridge.ThermalStatusLevel

/**
 * Snapshot of truthful, live device hardware telemetry read directly from Android system services.
 * Never fabricates charging state, temperature, Wi-Fi, cellular, or Bluetooth indicators.
 */
data class LiveHardwareTelemetry(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val batteryTempCelsius: Float,
    val thermalStatus: ThermalStatusLevel,
    val isWifiConnected: Boolean,
    val isMobileDataActive: Boolean,
    val isBluetoothActive: Boolean,
    val networkLabel: String
) {
    /**
     * Compact, truthful status line suitable for the foreground Bridge notification or status pill.
     * Emits only real active states (no fake symbols).
     */
    fun toCompactStatusSummary(): String {
        val parts = ArrayList<String>(5)
        if (isWifiConnected) parts.add("Wi-Fi")
        if (isMobileDataActive) {
            val cell = networkLabel.takeIf { it.isNotBlank() && it != "Wi-Fi" && it != "Offline" } ?: "Cellular"
            parts.add(cell)
        }
        if (isBluetoothActive) parts.add("BT")
        if (parts.isEmpty()) parts.add("Offline")

        val batPart = if (isCharging) "${batteryPercent}% Charging" else "${batteryPercent}%"
        parts.add(batPart)

        if (thermalStatus == ThermalStatusLevel.HOT || thermalStatus == ThermalStatusLevel.CRITICAL) {
            parts.add(String.format(java.util.Locale.US, "Hot %.0f°C", batteryTempCelsius))
        } else if (thermalStatus == ThermalStatusLevel.WARM && batteryTempCelsius >= 38f) {
            parts.add(String.format(java.util.Locale.US, "Warm %.0f°C", batteryTempCelsius))
        }
        return parts.joinToString(" • ")
    }
}

/**
 * Reads authentic live hardware telemetry from [BatteryManager], [PowerManager], [ConnectivityManager],
 * [BluetoothManager], and [TelephonyManager] with zero hardcoded mock numbers.
 */
class RealHardwareTelemetryProvider(
    private val appContext: Context
) {
    fun readLiveTelemetry(): LiveHardwareTelemetry {
        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val batteryPercent = readBatteryPercent(batteryIntent)
        val isCharging = readIsCharging(batteryIntent)
        val tempCelsius = readBatteryTempCelsius(batteryIntent)
        val thermalStatus = readThermalStatus(tempCelsius)
        val (isWifi, isMobile, cellLabel) = readNetworkRadios()
        val isBt = readIsBluetoothEnabled()

        val networkLabel = when {
            isWifi && isMobile && cellLabel.isNotBlank() -> "Wi-Fi + $cellLabel"
            isWifi -> "Wi-Fi"
            isMobile && cellLabel.isNotBlank() -> cellLabel
            isMobile -> "Cellular"
            isBt -> "Bluetooth"
            else -> "Offline"
        }

        return LiveHardwareTelemetry(
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            batteryTempCelsius = tempCelsius,
            thermalStatus = thermalStatus,
            isWifiConnected = isWifi,
            isMobileDataActive = isMobile,
            isBluetoothActive = isBt,
            networkLabel = networkLabel
        )
    }

    private fun readBatteryPercent(batteryIntent: Intent?): Int {
        val bm = runCatching {
            appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        }.getOrNull()
        val propLevel = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrNull()
        if (propLevel != null && propLevel in 0..100) {
            return propLevel
        }
        if (batteryIntent != null) {
            val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) {
                return ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            }
        }
        return -1
    }

    private fun readIsCharging(batteryIntent: Intent?): Boolean {
        if (batteryIntent != null) {
            val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            return status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0
        }
        val bm = runCatching {
            appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        }.getOrNull()
        return runCatching { bm?.isCharging == true }.getOrDefault(false)
    }

    private fun readBatteryTempCelsius(batteryIntent: Intent?): Float {
        val tenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths != null && tenths != Int.MIN_VALUE && tenths > -200 && tenths < 1200) {
            tenths / 10f
        } else {
            0f
        }
    }

    private fun readThermalStatus(batteryTempCelsius: Float): ThermalStatusLevel {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = runCatching {
                appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            }.getOrNull()
            val status = runCatching { pm?.currentThermalStatus }.getOrNull()
            if (status != null) {
                return when {
                    status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalStatusLevel.CRITICAL
                    status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatusLevel.HOT
                    status >= PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatusLevel.WARM
                    else -> classifyTempFallback(batteryTempCelsius)
                }
            }
        }
        return classifyTempFallback(batteryTempCelsius)
    }

    private fun classifyTempFallback(tempCelsius: Float): ThermalStatusLevel = when {
        tempCelsius >= 45f -> ThermalStatusLevel.CRITICAL
        tempCelsius >= 41f -> ThermalStatusLevel.HOT
        tempCelsius >= 38f -> ThermalStatusLevel.WARM
        else -> ThermalStatusLevel.NORMAL
    }

    private fun readNetworkRadios(): Triple<Boolean, Boolean, String> {
        val cm = runCatching {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return Triple(false, false, "")

        var wifi = false
        var mobile = false
        runCatching {
            val activeNet = cm.activeNetwork
            val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
            if (caps != null) {
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                mobile = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            }
            // Also inspect all registered networks so dual-active Wi-Fi + Cellular is reported truthfully
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@forEach
                if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mobile = true
                }
            }
        }

        val cellLabel = if (mobile) readCellularGenerationLabel() else ""
        return Triple(wifi, mobile, cellLabel)
    }

    private fun readCellularGenerationLabel(): String {
        val tm = runCatching {
            appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        }.getOrNull() ?: return "Cellular"
        val netType = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                tm.dataNetworkType
            } else {
                @Suppress("DEPRECATION")
                tm.networkType
            }
        }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)

        return when (netType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_HSPAP,
            TelephonyManager.NETWORK_TYPE_HSPA,
            TelephonyManager.NETWORK_TYPE_HSDPA,
            TelephonyManager.NETWORK_TYPE_HSUPA,
            TelephonyManager.NETWORK_TYPE_UMTS,
            TelephonyManager.NETWORK_TYPE_EVDO_0,
            TelephonyManager.NETWORK_TYPE_EVDO_A,
            TelephonyManager.NETWORK_TYPE_EVDO_B -> "3G"
            TelephonyManager.NETWORK_TYPE_EDGE,
            TelephonyManager.NETWORK_TYPE_GPRS,
            TelephonyManager.NETWORK_TYPE_CDMA -> "2G"
            else -> "Cellular"
        }
    }

    private fun readIsBluetoothEnabled(): Boolean {
        val bm = runCatching {
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }.getOrNull()
        return runCatching { bm?.adapter?.isEnabled == true }.getOrDefault(false)
    }
}
