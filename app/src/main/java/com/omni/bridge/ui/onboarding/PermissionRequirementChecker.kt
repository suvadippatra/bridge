package com.omni.bridge.ui.onboarding

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.TopologyMode
import com.omni.bridge.data.BridgeSettingsStore

enum class PreConnectScope(val title: String) {
    CONNECT("Device Link"),
    CONNECT_BLUETOOTH("Bluetooth Link"),
    CONNECT_WIFI("Wi-Fi Link"),
    CALLS("Remote Calls"),
    SMS("SMS & OTP Sync"),
    FILES("Wireless Files")
}

data class MissingRequirementItem(
    val id: String,
    val title: String,
    val explanation: String,
    val runtimePermissions: List<String> = emptyList(),
    val intentAction: String? = null,
    val usesPackageUri: Boolean = false
)

data class OnboardingStepSpec(
    val id: String,
    val title: String,
    val explanation: String,
    val badgeLabels: List<String>,
    val runtimePermissions: List<String> = emptyList(),
    val isStorageStep: Boolean = false,
    val isNotificationBatteryStep: Boolean = false
)

object PermissionRequirementChecker {

    /**
     * Fast 1-step welcome onboarding: only requests core Bluetooth & Nearby Wi-Fi discovery.
     * Calls, SMS, Storage, and Notification Listener are deferred to just-in-time
     * [PreConnectPermissionSheet] prompts when the user actually uses those features.
     */
    fun buildOnboardingSteps(): List<OnboardingStepSpec> = listOf(
        OnboardingStepSpec(
            id = "bluetooth_wifi",
            title = "Welcome to Bridge",
            explanation = "Link your phones and tablets locally over Bluetooth and Wi-Fi. Calls, SMS, files, and notifications are only requested when you use them.",
            badgeLabels = listOf("Nearby Bluetooth", "Local Wi-Fi", "Just-in-Time Privacy"),
            runtimePermissions = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    add(Manifest.permission.BLUETOOTH_SCAN)
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                    add(Manifest.permission.BLUETOOTH_ADVERTISE)
                } else {
                    add(Manifest.permission.BLUETOOTH)
                    add(Manifest.permission.BLUETOOTH_ADMIN)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
                } else {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        )
    )

    fun plainEnglishPermissionLabel(permission: String): String = when (permission) {
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH,
        Manifest.permission.BLUETOOTH_ADMIN -> "Nearby Bluetooth"
        Manifest.permission.NEARBY_WIFI_DEVICES,
        Manifest.permission.ACCESS_FINE_LOCATION -> "Local Wi-Fi Discovery"
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.CALL_PHONE -> "Call Control & Caller Status"
        Manifest.permission.READ_CALL_LOG -> "Recent Call History"
        Manifest.permission.READ_CONTACTS -> "Contacts Lookup"
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS -> "SMS & OTP Messages"
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE -> "Photos, Media & Files"
        Manifest.permission.RECORD_AUDIO -> "Microphone"
        Manifest.permission.CAMERA -> "Camera (QR Scan)"
        Manifest.permission.POST_NOTIFICATIONS -> "Sync Status Notifications"
        else -> "Device Access"
    }

    fun evaluateMissingRequirements(context: Context, scope: PreConnectScope): List<MissingRequirementItem> {
        val missing = mutableListOf<MissingRequirementItem>()
        val btPerms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            } else {
                add(Manifest.permission.BLUETOOTH)
                add(Manifest.permission.BLUETOOTH_ADMIN)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }.filter { !hasPerm(context, it) }

        val wifiPerms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }.filter { !hasPerm(context, it) }

        val checkBt = scope == PreConnectScope.CONNECT ||
            scope == PreConnectScope.CONNECT_BLUETOOTH ||
            scope == PreConnectScope.CALLS
        val checkWifi = scope == PreConnectScope.CONNECT ||
            scope == PreConnectScope.CONNECT_WIFI

        if (checkBt) {
            if (btPerms.isNotEmpty()) {
                missing += MissingRequirementItem(
                    id = "bt_perm",
                    title = "Nearby Bluetooth Permission",
                    explanation = "Required to discover and link nearby devices.",
                    runtimePermissions = btPerms
                )
            }
        }

        if (scope == PreConnectScope.CONNECT || scope == PreConnectScope.CONNECT_BLUETOOTH) {
            val btAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (btAdapter != null && !btAdapter.isEnabled) {
                missing += MissingRequirementItem(
                    id = "bt_radio",
                    title = "Bluetooth Radio Off",
                    explanation = "Turn on Bluetooth for link discovery and wakeup.",
                    intentAction = BluetoothAdapter.ACTION_REQUEST_ENABLE
                )
            }
        }

        if (checkWifi) {
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiMgr != null && !wifiMgr.isWifiEnabled) {
                missing += MissingRequirementItem(
                    id = "wifi_radio",
                    title = "Wi-Fi Radio Off",
                    explanation = "Enable Wi-Fi for high-speed Wi-Fi and LAN transfers.",
                    intentAction = Settings.ACTION_WIFI_SETTINGS
                )
            }
            if (wifiPerms.isNotEmpty()) {
                missing += MissingRequirementItem(
                    id = "wifi_perm",
                    title = "Nearby Wi-Fi Permission",
                    explanation = "Required to connect over Wi-Fi Direct and local LAN.",
                    runtimePermissions = wifiPerms
                )
            }
        }

        if (scope == PreConnectScope.CALLS) {
            val callPerms = listOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS
            ).filter { !hasPerm(context, it) }
            if (callPerms.isNotEmpty()) {
                missing += MissingRequirementItem(
                    id = "calls_perm",
                    title = "Calls, Contacts & Call Log",
                    explanation = "Lets you see caller names, answer calls, and dial remotely.",
                    runtimePermissions = callPerms
                )
            }
        }

        if (scope == PreConnectScope.SMS) {
            val smsPerms = listOf(
                Manifest.permission.SEND_SMS,
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_SMS
            ).filter { !hasPerm(context, it) }
            if (smsPerms.isNotEmpty()) {
                missing += MissingRequirementItem(
                    id = "sms_perm",
                    title = "SMS & OTP Sync",
                    explanation = "Required to read conversations, send replies, and copy OTPs.",
                    runtimePermissions = smsPerms
                )
            }
        }

        if (scope == PreConnectScope.FILES) {
            val allFilesOk = isStorageSatisfied(context)
            if (!allFilesOk) {
                missing += MissingRequirementItem(
                    id = "storage_perm",
                    title = "Storage & Wireless Files",
                    explanation = "Required to browse folders, stream videos, and transfer files.",
                    runtimePermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) emptyList()
                    else buildList {
                        add(Manifest.permission.READ_EXTERNAL_STORAGE)
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
                    }.filter { !hasPerm(context, it) },
                    intentAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                    } else null,
                    usesPackageUri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                )
            }
        }
        return missing
    }

    fun checkRequirements(context: Context, scope: PreConnectScope): List<MissingRequirementItem> =
        evaluateMissingRequirements(context, scope)

    fun getMissingPermissions(context: Context, scope: PreConnectScope = PreConnectScope.CONNECT): List<String> =
        evaluateMissingRequirements(context, scope).flatMap { it.runtimePermissions }.distinct()

    fun getAllMissingRuntimePermissions(context: Context): List<String> = buildList {
        PreConnectScope.entries.forEach { scope ->
            addAll(getMissingPermissions(context, scope))
        }
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.distinct().filter { !hasPerm(context, it) }

    fun getMissingRuntimePermissionsForCapability(context: Context, capId: String): List<String> = when (capId) {
        "bt_wifi_runtime" -> getMissingPermissions(context, PreConnectScope.CONNECT)
        "calls_sms_runtime" -> (
            getMissingPermissions(context, PreConnectScope.CALLS) +
                getMissingPermissions(context, PreConnectScope.SMS)
            ).distinct()
        "mic_camera_runtime" -> listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        ).filter { !hasPerm(context, it) }
        "post_notifications" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPerm(context, Manifest.permission.POST_NOTIFICATIONS)
        ) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        "all_files" -> if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            getMissingPermissions(context, PreConnectScope.FILES)
        } else emptyList()
        else -> emptyList()
    }

    fun isOnboardingStepSatisfied(context: Context, step: OnboardingStepSpec): Boolean = when {
        step.isStorageStep -> isStorageSatisfied(context)
        step.isNotificationBatteryStep -> isNotificationListenerEnabled(context) &&
            isIgnoringBatteryOptimizations(context) &&
            step.runtimePermissions.all { hasPerm(context, it) }
        else -> step.runtimePermissions.all { hasPerm(context, it) }
    }

    fun isStorageSatisfied(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
    } else {
        hasPerm(context, Manifest.permission.READ_EXTERNAL_STORAGE) &&
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || hasPerm(context, Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }

    fun hasPerm(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun isNotificationListenerEnabled(context: Context): Boolean = runCatching {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }.getOrDefault(false)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }.getOrDefault(false)

    fun resolveStepSettingsIntent(context: Context, step: OnboardingStepSpec): android.content.Intent? {
        if (step.isStorageStep && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isStorageSatisfied(context)) {
            return android.content.Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                android.net.Uri.parse("package:${context.packageName}")
            )
        }
        if (step.isNotificationBatteryStep) {
            if (!isNotificationListenerEnabled(context)) {
                return android.content.Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
            if (!isIgnoringBatteryOptimizations(context)) {
                return android.content.Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:${context.packageName}")
                )
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun detectActiveSimSlotLabels(context: Context): List<String> {
        if (!hasPerm(context, Manifest.permission.READ_PHONE_STATE)) return emptyList()
        return runCatching {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            val subs = sm?.activeSubscriptionInfoList.orEmpty()
            subs.sortedBy { it.simSlotIndex }.mapIndexed { idx, info ->
                val carrier = info.displayName?.toString()?.trim()?.takeIf { it.isNotBlank() }
                    ?: info.carrierName?.toString()?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Slot ${idx + 1}"
                "SIM ${idx + 1} ($carrier)"
            }
        }.getOrDefault(emptyList())
    }

    fun readLocalCapabilities(
        context: Context,
        hasSimCard: Boolean,
        sessionAuthToken: String = "",
        allowReceiverBroadcast: Boolean = true
    ): com.omni.bridge.PeerCapabilityMatrix {
        val hasCalls = hasPerm(context, Manifest.permission.READ_PHONE_STATE) &&
            hasPerm(context, Manifest.permission.CALL_PHONE)
        val hasSms = hasPerm(context, Manifest.permission.SEND_SMS) &&
            hasPerm(context, Manifest.permission.READ_SMS)
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val supports5Ghz = runCatching { wm?.is5GHzBandSupported == true }.getOrDefault(false)
        val canCaptureAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val isDefaultDialer = runCatching {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage == context.packageName
        }.getOrDefault(false)
        val isDefaultSms = runCatching {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        }.getOrDefault(false)
        val simLabels = if (hasSimCard) detectActiveSimSlotLabels(context) else emptyList()

        return com.omni.bridge.PeerCapabilityMatrix(
            hasSimCard = hasSimCard,
            isDefaultDialerApp = isDefaultDialer,
            isDefaultSmsApp = isDefaultSms,
            hasCallPermissions = hasCalls,
            hasSmsPermissions = hasSms,
            hasStoragePermission = isStorageSatisfied(context),
            hasNotificationAccess = isNotificationListenerEnabled(context),
            hasAccessibilityControl = isAccessibilityServiceEnabled(context),
            sessionAuthToken = sessionAuthToken,
            supports5Ghz = supports5Ghz,
            androidSdkVersion = Build.VERSION.SDK_INT,
            androidReleaseName = Build.VERSION.RELEASE ?: "8.0",
            canCaptureSystemAudio = canCaptureAudio,
            allowReceiverStudioBroadcast = allowReceiverBroadcast,
            supportsDualSim = simLabels.size >= 2,
            simSlotLabels = simLabels
        )
    }

    fun isDndPolicyGranted(context: Context): Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    fun isAccessibilityServiceEnabled(context: Context): Boolean = runCatching {
        val expected = "${context.packageName}/${com.omni.bridge.AutoBypassAccessibilityService::class.java.name}"
        val shortName = "${context.packageName}/.AutoBypassAccessibilityService"
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        com.omni.bridge.AutoBypassAccessibilityService.isConnected.value ||
            enabled.contains(expected) ||
            enabled.contains(shortName)
    }.getOrDefault(false)

    fun buildCapabilityStatusList(context: Context): List<com.omni.bridge.ui.CapabilityStatus> {
        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPerm(context, Manifest.permission.BLUETOOTH_SCAN) &&
                hasPerm(context, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPerm(context, Manifest.permission.BLUETOOTH)
        }
        val wifiOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPerm(context, Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            hasPerm(context, Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val callsOk = hasPerm(context, Manifest.permission.READ_PHONE_STATE) &&
            hasPerm(context, Manifest.permission.CALL_PHONE)
        val smsOk = hasPerm(context, Manifest.permission.SEND_SMS) &&
            hasPerm(context, Manifest.permission.READ_SMS)
        val storageOk = isStorageSatisfied(context)
        val micCamOk = hasPerm(context, Manifest.permission.RECORD_AUDIO) &&
            hasPerm(context, Manifest.permission.CAMERA)
        val postNotifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPerm(context, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
        val notifOk = isNotificationListenerEnabled(context)
        val batteryOk = isIgnoringBatteryOptimizations(context)
        val dndOk = isDndPolicyGranted(context)
        val accessibilityOk = isAccessibilityServiceEnabled(context)
        val isDefaultDialer = runCatching {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage == context.packageName
        }.getOrDefault(false)

        return buildList {
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "battery_opt",
                    title = "Unrestricted Battery",
                    detail = "Prevents sleep disconnects in 6hr+ Backpack",
                    isGranted = batteryOk,
                    isSystemSetting = true
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "bt_wifi_runtime",
                    title = "Bluetooth & Nearby Wi-Fi",
                    detail = "Discovers and links nearby devices",
                    isGranted = btOk && wifiOk,
                    isSystemSetting = false
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "calls_sms_runtime",
                    title = "Calls, Contacts & SMS",
                    detail = "Remote dialing, call alerts, and OTP copy",
                    isGranted = callsOk && smsOk,
                    isSystemSetting = false
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "all_files",
                    title = "Wireless File Access",
                    detail = "Browses folders and streams media",
                    isGranted = storageOk,
                    isSystemSetting = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "mic_camera_runtime",
                    title = "Microphone & Camera",
                    detail = "Live mic broadcast and QR pairing scan",
                    isGranted = micCamOk,
                    isSystemSetting = false
                )
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(
                    com.omni.bridge.ui.CapabilityStatus(
                        id = "post_notifications",
                        title = "Background Notifications",
                        detail = "Shows transport & incoming stream alerts",
                        isGranted = postNotifOk,
                        isSystemSetting = false
                    )
                )
            }
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "notif_listener",
                    title = "Notification Mirroring",
                    detail = "Forwards app alerts and caller ID",
                    isGranted = notifOk,
                    isSystemSetting = true
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "dnd_policy",
                    title = "Speaker Guard DND Access",
                    detail = "Silences ringtone & alerts in Backpack",
                    isGranted = dndOk,
                    isSystemSetting = true
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "accessibility",
                    title = "Bank Guard & Accessibility",
                    detail = "Auto-pauses capture in UPI/banking apps",
                    isGranted = accessibilityOk,
                    isSystemSetting = true
                )
            )
            add(
                com.omni.bridge.ui.CapabilityStatus(
                    id = "default_dialer",
                    title = "Optional Call Audio Role",
                    detail = "Optional hardware call routing role",
                    isGranted = isDefaultDialer,
                    isSystemSetting = true
                )
            )
        }
    }
}
