package io.github.xom11.vibedebug.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.BatteryManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.xom11.vibedebug.model.DevState

object SettingsKeys {
    const val DEV_OPTIONS: String = Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    const val ADB_ENABLED: String = Settings.Global.ADB_ENABLED
    const val ADB_WIFI_ENABLED: String = "adb_wifi_enabled"
    const val STAY_ON_WHILE_PLUGGED_IN: String = Settings.Global.STAY_ON_WHILE_PLUGGED_IN
    const val WIFI_ON: String = Settings.Global.WIFI_ON
    const val STAY_ON_MASK_USB_ONLY: Int = BatteryManager.BATTERY_PLUGGED_USB // 2
    const val STAY_ON_MASK_USB_AND_AC: Int =
        BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB // 3
    const val STAY_ON_MASK_ALL_CHARGERS: Int =
        BatteryManager.BATTERY_PLUGGED_AC or
            BatteryManager.BATTERY_PLUGGED_USB or
            BatteryManager.BATTERY_PLUGGED_WIRELESS // 7
    const val STAY_ON_MASK: Int = STAY_ON_MASK_USB_ONLY
}

/** Inspects sticky USB and battery state to distinguish wall charging from active USB/ADB connections. */
object UsbConnectionInspector {
    const val ACTION_USB_STATE: String = "android.hardware.usb.action.USB_STATE"
    const val EXTRA_CONNECTED: String = "connected"
    const val EXTRA_CONFIGURED: String = "configured"
    const val EXTRA_ADB: String = "adb"

    fun isUsbAdbConnected(usbStateIntent: Intent?): Boolean {
        if (usbStateIntent == null) return false
        return usbStateIntent.getBooleanExtra(EXTRA_CONNECTED, false) &&
            usbStateIntent.getBooleanExtra(EXTRA_CONFIGURED, false) &&
            usbStateIntent.getBooleanExtra(EXTRA_ADB, false)
    }

    fun isAcPowered(batteryIntent: Intent?): Boolean {
        if (batteryIntent == null) return false
        return (batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) and BatteryManager.BATTERY_PLUGGED_AC) != 0
    }

    fun isUsbAdbOverAc(context: Context, latestUsbState: Intent? = null): Boolean {
        val appContext = context.applicationContext ?: context
        val usbIntent = latestUsbState ?: readStickyBroadcast(appContext, ACTION_USB_STATE)
        if (!isUsbAdbConnected(usbIntent)) return false
        val batteryIntent = readStickyBroadcast(appContext, Intent.ACTION_BATTERY_CHANGED)
        return isAcPowered(batteryIntent)
    }

    private fun readStickyBroadcast(context: Context, action: String): Intent? =
        runCatching {
            ContextCompat.registerReceiver(context, null, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
        }.getOrNull()
}

enum class WirelessSwitchResult {
    UPDATED,
    WIFI_NOT_CONNECTED,
    UNAVAILABLE,
}

data class DebugDisableResult(
    val changed: Boolean,
    val prevDev: Boolean,
    val prevUsb: Boolean,
    val prevWifi: Boolean,
    val remainingDev: Boolean,
    val remainingUsb: Boolean,
    val remainingWifi: Boolean,
) {
    val anyDebugRemaining: Boolean get() = remainingDev || remainingUsb || remainingWifi
}

interface SettingsGateway {
    val supportsWirelessAdb: Boolean
    fun hasWriteSecureSettings(): Boolean
    fun isDevOptionsEnabled(): Boolean
    fun isAdbEnabled(): Boolean
    fun isWirelessAdbEnabled(): Boolean
    fun isKeepAwakeEnabled(): Boolean = false
    fun getKeepAwakeMask(): Int = if (isKeepAwakeEnabled()) SettingsKeys.STAY_ON_MASK else 0
    fun isWifiEnabled(): Boolean = true
    fun isDebuggingBlockedByPolicy(): Boolean = false
    fun getScreenOffTimeoutMs(): Int = -1
    fun putDevOptionsEnabled(enabled: Boolean): Boolean
    fun putAdbEnabled(enabled: Boolean): Boolean
    fun putWirelessAdbEnabled(enabled: Boolean): Boolean
    fun putKeepAwakeEnabled(enabled: Boolean): Boolean = false
    fun putKeepAwakeMask(mask: Int): Boolean = putKeepAwakeEnabled(mask != 0)
}

/** Gateway backed by Android [Settings.Global] and [UserManager]. */
class AndroidSettingsGateway(private val context: Context) : SettingsGateway {

    override val supportsWirelessAdb: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    override fun hasWriteSecureSettings(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun isDevOptionsEnabled(): Boolean = readGlobalInt(SettingsKeys.DEV_OPTIONS) == 1

    override fun isAdbEnabled(): Boolean = readGlobalInt(SettingsKeys.ADB_ENABLED) == 1

    override fun isWirelessAdbEnabled(): Boolean {
        if (!supportsWirelessAdb) return false
        return readGlobalInt(SettingsKeys.ADB_WIFI_ENABLED) == 1
    }

    override fun getKeepAwakeMask(): Int = readGlobalInt(SettingsKeys.STAY_ON_WHILE_PLUGGED_IN)

    override fun isKeepAwakeEnabled(): Boolean = getKeepAwakeMask() != 0

    override fun isWifiEnabled(): Boolean =
        try {
            Settings.Global.getInt(context.contentResolver, SettingsKeys.WIFI_ON, 1) != 0
        } catch (_: Exception) {
            true
        }

    override fun isDebuggingBlockedByPolicy(): Boolean {
        return try {
            val userManager = context.getSystemService(UserManager::class.java) ?: return false
            userManager.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES)
        } catch (_: Exception) {
            false
        }
    }

    override fun getScreenOffTimeoutMs(): Int {
        return try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
        } catch (_: Exception) {
            -1
        }
    }

    override fun putDevOptionsEnabled(enabled: Boolean): Boolean =
        writeGlobalInt(SettingsKeys.DEV_OPTIONS, if (enabled) 1 else 0)

    override fun putAdbEnabled(enabled: Boolean): Boolean =
        writeGlobalInt(SettingsKeys.ADB_ENABLED, if (enabled) 1 else 0)

    override fun putWirelessAdbEnabled(enabled: Boolean): Boolean {
        if (!supportsWirelessAdb) return false
        return writeGlobalInt(SettingsKeys.ADB_WIFI_ENABLED, if (enabled) 1 else 0)
    }

    override fun putKeepAwakeMask(mask: Int): Boolean =
        writeGlobalInt(SettingsKeys.STAY_ON_WHILE_PLUGGED_IN, mask.coerceAtLeast(0))

    override fun putKeepAwakeEnabled(enabled: Boolean): Boolean =
        putKeepAwakeMask(if (enabled) SettingsKeys.STAY_ON_MASK else 0)

    /** Registers [observer] on all developer setting keys supported by this device. */
    fun registerObserver(observer: ContentObserver) {
        val resolver = context.contentResolver
        val watchedKeys = buildList {
            add(SettingsKeys.DEV_OPTIONS)
            add(SettingsKeys.ADB_ENABLED)
            add(SettingsKeys.STAY_ON_WHILE_PLUGGED_IN)
            add(SettingsKeys.WIFI_ON)
            if (supportsWirelessAdb) {
                add(SettingsKeys.ADB_WIFI_ENABLED)
            }
        }
        watchedKeys.forEach { key ->
            resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
        }
    }

    fun unregisterObserver(observer: ContentObserver) {
        runCatching {
            context.contentResolver.unregisterContentObserver(observer)
        }
    }

    private fun readGlobalInt(key: String): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, key, 0)
        } catch (_: Exception) {
            0
        }
    }

    private fun writeGlobalInt(key: String, value: Int): Boolean {
        return try {
            Settings.Global.putInt(context.contentResolver, key, value)
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }
}

/** Coordinates safe reads and writes for developer, debugging, and keep-awake settings. */
class DevSettingsController(private val gateway: SettingsGateway) {

    fun hasWritePermission(): Boolean = gateway.hasWriteSecureSettings()

    fun readState(): DevState {
        val wirelessSupported = gateway.supportsWirelessAdb
        return DevState(
            devOptionsEnabled = gateway.isDevOptionsEnabled(),
            adbEnabled = gateway.isAdbEnabled(),
            wirelessAdbEnabled = if (wirelessSupported) gateway.isWirelessAdbEnabled() else false,
            keepAwakeEnabled = gateway.isKeepAwakeEnabled(),
            supportsWirelessAdb = wirelessSupported,
            blockedByPolicy = gateway.isDebuggingBlockedByPolicy(),
            isWifiEnabled = gateway.isWifiEnabled()
        )
    }

    fun setUsbDebugging(enabled: Boolean): Boolean {
        if (!canMutateDebugging()) return false
        if (enabled && !ensureDevOptionsEnabled()) return false
        return gateway.putAdbEnabled(enabled)
    }

    fun setWirelessDebuggingWithResult(enabled: Boolean): WirelessSwitchResult {
        if (!canMutateDebugging() || !gateway.supportsWirelessAdb) {
            return WirelessSwitchResult.UNAVAILABLE
        }
        if (enabled && !gateway.isWifiEnabled()) {
            return WirelessSwitchResult.WIFI_NOT_CONNECTED
        }
        if (enabled && !ensureDevOptionsEnabled()) {
            return WirelessSwitchResult.UNAVAILABLE
        }
        return if (gateway.putWirelessAdbEnabled(enabled)) {
            WirelessSwitchResult.UPDATED
        } else {
            WirelessSwitchResult.UNAVAILABLE
        }
    }

    fun setWirelessDebugging(enabled: Boolean): Boolean =
        setWirelessDebuggingWithResult(enabled) == WirelessSwitchResult.UPDATED

    fun setDeveloperOptions(enabled: Boolean): Boolean {
        if (!canMutateDebugging()) return false
        if (enabled) {
            return gateway.putDevOptionsEnabled(true)
        }
        gateway.putAdbEnabled(false)
        if (gateway.supportsWirelessAdb) {
            gateway.putWirelessAdbEnabled(false)
        }
        return gateway.putDevOptionsEnabled(false)
    }

    fun resolveKeepAwakeMask(
        keepAwakeOnUsb: Boolean,
        adbEnabled: Boolean,
        blockedByPolicy: Boolean,
        mode: KeepAwakeMode = KeepAwakeMode.USB_ONLY,
        usbAdbOverAc: Boolean = false,
    ): Int {
        if (!keepAwakeOnUsb || !adbEnabled || blockedByPolicy) return 0
        return when (mode) {
            KeepAwakeMode.ALL_CHARGERS -> SettingsKeys.STAY_ON_MASK_ALL_CHARGERS
            KeepAwakeMode.USB_ONLY ->
                if (usbAdbOverAc) SettingsKeys.STAY_ON_MASK_USB_AND_AC else SettingsKeys.STAY_ON_MASK_USB_ONLY
        }
    }

    fun setKeepAwake(enabled: Boolean, mode: KeepAwakeMode = KeepAwakeMode.USB_ONLY): Boolean {
        if (!gateway.hasWriteSecureSettings()) return false
        return gateway.putKeepAwakeMask(if (enabled) mode.baseMask else 0)
    }

    /** Syncs STAY_ON_WHILE_PLUGGED_IN to match active USB Debugging when [keepAwakeOnUsb] is armed. */
    fun syncKeepAwakeWithUsb(
        keepAwakeOnUsb: Boolean,
        mode: KeepAwakeMode = KeepAwakeMode.USB_ONLY,
        usbAdbOverAc: Boolean = false,
    ) {
        if (!gateway.hasWriteSecureSettings()) return
        val desiredMask = resolveKeepAwakeMask(
            keepAwakeOnUsb = keepAwakeOnUsb,
            adbEnabled = gateway.isAdbEnabled(),
            blockedByPolicy = gateway.isDebuggingBlockedByPolicy(),
            mode = mode,
            usbAdbOverAc = usbAdbOverAc,
        )
        if (gateway.getKeepAwakeMask() != desiredMask) {
            gateway.putKeepAwakeMask(desiredMask)
        }
    }

    fun toggleUsbDebugging(): Boolean = setUsbDebugging(!gateway.isAdbEnabled())

    fun toggleWirelessDebuggingWithResult(): WirelessSwitchResult {
        if (!gateway.supportsWirelessAdb) return WirelessSwitchResult.UNAVAILABLE
        return setWirelessDebuggingWithResult(!gateway.isWirelessAdbEnabled())
    }

    fun toggleWirelessDebugging(): Boolean =
        toggleWirelessDebuggingWithResult() == WirelessSwitchResult.UPDATED

    fun toggleDeveloperOptions(): Boolean = setDeveloperOptions(!gateway.isDevOptionsEnabled())

    fun toggleKeepAwake(): Boolean = setKeepAwake(!gateway.isKeepAwakeEnabled())

    /** Disables debugging flags in a single pass for rule enforcement, avoiding extra status reads. */
    fun disableDebuggingForRule(turnOffDevOptions: Boolean): DebugDisableResult? {
        if (!canMutateDebugging()) return null
        val wirelessSupported = gateway.supportsWirelessAdb
        val prevDev = gateway.isDevOptionsEnabled()
        val prevUsb = gateway.isAdbEnabled()
        val prevWifi = if (wirelessSupported) gateway.isWirelessAdbEnabled() else false
        val needsDisable = if (turnOffDevOptions) {
            prevDev || prevUsb || prevWifi
        } else {
            prevUsb || prevWifi
        }
        if (!needsDisable) {
            return DebugDisableResult(
                changed = false,
                prevDev = prevDev,
                prevUsb = prevUsb,
                prevWifi = prevWifi,
                remainingDev = prevDev,
                remainingUsb = prevUsb,
                remainingWifi = prevWifi,
            )
        }

        var changed = false
        if (turnOffDevOptions) {
            val adbOk = if (prevUsb) gateway.putAdbEnabled(false) else false
            val wifiOk = if (wirelessSupported && prevWifi) gateway.putWirelessAdbEnabled(false) else false
            val devOk = if (prevDev) gateway.putDevOptionsEnabled(false) else false
            changed = devOk || adbOk || wifiOk
        } else {
            if (prevUsb) {
                changed = gateway.putAdbEnabled(false) || changed
            }
            if (wirelessSupported && prevWifi) {
                changed = gateway.putWirelessAdbEnabled(false) || changed
            }
        }

        val remainingDev = gateway.isDevOptionsEnabled()
        val remainingUsb = gateway.isAdbEnabled()
        val remainingWifi = if (wirelessSupported) gateway.isWirelessAdbEnabled() else false
        return DebugDisableResult(
            changed = changed,
            prevDev = prevDev,
            prevUsb = prevUsb,
            prevWifi = prevWifi,
            remainingDev = remainingDev,
            remainingUsb = remainingUsb,
            remainingWifi = remainingWifi,
        )
    }

    private fun canMutateDebugging(): Boolean =
        !gateway.isDebuggingBlockedByPolicy() && gateway.hasWriteSecureSettings()

    private fun ensureDevOptionsEnabled(): Boolean =
        gateway.isDevOptionsEnabled() || gateway.putDevOptionsEnabled(true)
}
