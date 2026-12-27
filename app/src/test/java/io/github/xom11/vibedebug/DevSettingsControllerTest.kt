package io.github.xom11.vibedebug

import io.github.xom11.vibedebug.data.DevSettingsController
import io.github.xom11.vibedebug.data.KeepAwakeMode
import io.github.xom11.vibedebug.data.SettingsGateway
import io.github.xom11.vibedebug.data.SettingsKeys
import io.github.xom11.vibedebug.data.WirelessSwitchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevSettingsControllerTest {

    private class FakeSettingsGateway(
        override var supportsWirelessAdb: Boolean = true,
        var hasPermission: Boolean = true,
        var devOptions: Boolean = false,
        var adb: Boolean = false,
        var wirelessAdb: Boolean = false,
        var keepAwake: Boolean = false,
        var awakeMask: Int = if (keepAwake) SettingsKeys.STAY_ON_MASK else 0,
        var blockedByPolicy: Boolean = false,
        var wifiEnabled: Boolean = true,
        var screenOffTimeout: Int = 30_000,
    ) : SettingsGateway {
        val writeLog = mutableListOf<Pair<String, Boolean>>()
        var keepAwakeReads = 0
        var wifiReads = 0

        override fun hasWriteSecureSettings(): Boolean = hasPermission
        override fun isDevOptionsEnabled(): Boolean = devOptions
        override fun isAdbEnabled(): Boolean = adb
        override fun isWirelessAdbEnabled(): Boolean = wirelessAdb
        override fun isKeepAwakeEnabled(): Boolean {
            keepAwakeReads++
            return awakeMask != 0
        }
        override fun getKeepAwakeMask(): Int {
            keepAwakeReads++
            return awakeMask
        }
        override fun isWifiEnabled(): Boolean {
            wifiReads++
            return wifiEnabled
        }
        override fun isDebuggingBlockedByPolicy(): Boolean = blockedByPolicy
        override fun getScreenOffTimeoutMs(): Int = screenOffTimeout

        override fun putDevOptionsEnabled(enabled: Boolean): Boolean {
            if (!hasPermission) return false
            devOptions = enabled
            writeLog += "development_settings_enabled" to enabled
            return true
        }

        override fun putAdbEnabled(enabled: Boolean): Boolean {
            if (!hasPermission) return false
            adb = enabled
            writeLog += "adb_enabled" to enabled
            return true
        }

        override fun putWirelessAdbEnabled(enabled: Boolean): Boolean {
            if (!hasPermission || !supportsWirelessAdb) return false
            wirelessAdb = enabled
            writeLog += "adb_wifi_enabled" to enabled
            return true
        }

        override fun putKeepAwakeEnabled(enabled: Boolean): Boolean =
            putKeepAwakeMask(if (enabled) SettingsKeys.STAY_ON_MASK else 0)

        override fun putKeepAwakeMask(mask: Int): Boolean {
            if (!hasPermission) return false
            awakeMask = mask.coerceAtLeast(0)
            keepAwake = awakeMask != 0
            writeLog += "stay_on_while_plugged_in" to keepAwake
            return true
        }
    }

    @Test
    fun `enabling USB debugging when developer options is OFF auto-enables developer options first`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            devOptions = false,
            adb = false,
            wirelessAdb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.setUsbDebugging(true))
        assertEquals(
            listOf(
                "development_settings_enabled" to true,
                "adb_enabled" to true
            ),
            gateway.writeLog
        )
        val state = controller.readState()
        assertTrue(state.devOptionsEnabled)
        assertTrue(state.adbEnabled)
    }

    @Test
    fun `enabling wireless debugging when developer options is OFF auto-enables developer options first`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = false,
            adb = false,
            wirelessAdb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.setWirelessDebugging(true))
        assertEquals(
            listOf(
                "development_settings_enabled" to true,
                "adb_wifi_enabled" to true
            ),
            gateway.writeLog
        )
        assertTrue(controller.readState().wirelessAdbEnabled)
    }

    @Test
    fun `turning off developer options cascades off USB and wireless debugging`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = true
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.setDeveloperOptions(false))
        assertEquals(
            listOf(
                "adb_enabled" to false,
                "adb_wifi_enabled" to false,
                "development_settings_enabled" to false
            ),
            gateway.writeLog
        )
        val state = controller.readState()
        assertFalse(state.devOptionsEnabled)
        assertFalse(state.adbEnabled)
        assertFalse(state.wirelessAdbEnabled)
    }

    @Test
    fun `turning off developer options on pre-Android 11 skips wireless debugging write`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = false,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.setDeveloperOptions(false))
        assertEquals(
            listOf(
                "adb_enabled" to false,
                "development_settings_enabled" to false
            ),
            gateway.writeLog
        )
    }

    @Test
    fun `unprivileged mode blocks all write operations safely`() {
        val gateway = FakeSettingsGateway(
            hasPermission = false,
            devOptions = true,
            adb = true
        )
        val controller = DevSettingsController(gateway)

        assertFalse(controller.setUsbDebugging(false))
        assertFalse(controller.setWirelessDebugging(true))
        assertFalse(controller.setDeveloperOptions(false))
        assertFalse(controller.setKeepAwake(true))
        assertFalse(controller.toggleKeepAwake())
        assertFalse(controller.toggleDeveloperOptions())
        assertTrue(gateway.writeLog.isEmpty())
    }

    @Test
    fun `toggleUsbDebugging flips state and auto-enables dev options when turning ON`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            devOptions = false,
            adb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.toggleUsbDebugging())
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)

        assertTrue(controller.toggleUsbDebugging())
        assertTrue(gateway.devOptions)
        assertFalse(gateway.adb)
    }

    @Test
    fun `toggleWirelessDebugging flips state and auto-enables dev options when turning ON`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = false,
            adb = false,
            wirelessAdb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.toggleWirelessDebugging())
        assertTrue(gateway.devOptions)
        assertTrue(gateway.wirelessAdb)

        assertTrue(controller.toggleWirelessDebugging())
        assertTrue(gateway.devOptions)
        assertFalse(gateway.wirelessAdb)
    }

    @Test
    fun `toggleWirelessDebugging fails cleanly when unsupported or unprivileged`() {
        val unsupportedGateway = FakeSettingsGateway(
            supportsWirelessAdb = false,
            hasPermission = true
        )
        assertFalse(DevSettingsController(unsupportedGateway).toggleWirelessDebugging())
        assertTrue(unsupportedGateway.writeLog.isEmpty())

        val unprivilegedGateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = false
        )
        assertFalse(DevSettingsController(unprivilegedGateway).toggleWirelessDebugging())
        assertTrue(unprivilegedGateway.writeLog.isEmpty())
    }

    @Test
    fun `keepAwake setter and toggle update state when privileged`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            keepAwake = false
        )
        val controller = DevSettingsController(gateway)

        assertFalse(controller.readState().keepAwakeEnabled)
        assertTrue(controller.setKeepAwake(true))
        assertTrue(controller.readState().keepAwakeEnabled)

        assertTrue(controller.toggleKeepAwake())
        assertFalse(controller.readState().keepAwakeEnabled)
        assertEquals(
            listOf(
                "stay_on_while_plugged_in" to true,
                "stay_on_while_plugged_in" to false
            ),
            gateway.writeLog
        )
    }

    @Test
    fun `toggleDeveloperOptions flips ON and cascades OFF cleanly`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = false,
            adb = false,
            wirelessAdb = false
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.toggleDeveloperOptions())
        assertTrue(controller.readState().devOptionsEnabled)

        gateway.adb = true
        gateway.wirelessAdb = true
        assertTrue(controller.toggleDeveloperOptions())
        val after = controller.readState()
        assertFalse(after.devOptionsEnabled)
        assertFalse(after.adbEnabled)
        assertFalse(after.wirelessAdbEnabled)
    }

    @Test
    fun `blockedByPolicy prevents all debugging mutations even with permission`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = true,
            blockedByPolicy = true
        )
        val controller = DevSettingsController(gateway)

        assertTrue(controller.readState().blockedByPolicy)
        assertFalse(controller.setUsbDebugging(false))
        assertFalse(controller.setWirelessDebugging(false))
        assertFalse(controller.setDeveloperOptions(false))
        assertFalse(controller.toggleUsbDebugging())
        assertFalse(controller.toggleWirelessDebugging())
        assertFalse(controller.toggleDeveloperOptions())
        assertTrue(gateway.writeLog.isEmpty())
    }

    @Test
    fun `setWirelessDebuggingWithResult warns and skips write when Wi-Fi is off while still allowing turn-off`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            wirelessAdb = false,
            wifiEnabled = false
        )
        val controller = DevSettingsController(gateway)

        assertFalse(controller.readState().isWifiEnabled)
        assertEquals(WirelessSwitchResult.WIFI_NOT_CONNECTED, controller.setWirelessDebuggingWithResult(true))
        assertTrue(gateway.writeLog.isEmpty())
        assertFalse(controller.readState().wirelessAdbEnabled)

        gateway.wirelessAdb = true
        assertEquals(WirelessSwitchResult.UPDATED, controller.setWirelessDebuggingWithResult(false))
        assertEquals(listOf("adb_wifi_enabled" to false), gateway.writeLog)
        assertFalse(controller.readState().wirelessAdbEnabled)
    }

    @Test
    fun `syncKeepAwakeWithUsb enables stay_on when USB is ON disables when OFF and avoids redundant writes`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            devOptions = true,
            adb = true,
            keepAwake = false
        )
        val controller = DevSettingsController(gateway)

        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = false)
        assertTrue(gateway.writeLog.isEmpty())

        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = true)
        assertEquals(listOf("stay_on_while_plugged_in" to true), gateway.writeLog)
        assertTrue(controller.readState().keepAwakeEnabled)

        // Calling sync again when already matching should not write redundantly.
        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = true)
        assertEquals(1, gateway.writeLog.size)

        gateway.adb = false
        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = true)
        assertEquals(
            listOf(
                "stay_on_while_plugged_in" to true,
                "stay_on_while_plugged_in" to false
            ),
            gateway.writeLog
        )
        assertFalse(controller.readState().keepAwakeEnabled)
    }

    @Test
    fun `disableDebuggingForRule disables dev usb and wireless in priority order without reading keepAwake or wifi`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = true,
            keepAwake = true,
            wifiEnabled = true,
        )
        val controller = DevSettingsController(gateway)

        val result = controller.disableDebuggingForRule(turnOffDevOptions = true)
        assertTrue(result != null && result.changed)
        assertTrue(result!!.prevDev && result.prevUsb && result.prevWifi)
        assertFalse(result.remainingUsb)
        assertFalse(result.anyDebugRemaining)
        assertEquals(0, gateway.keepAwakeReads)
        assertEquals(0, gateway.wifiReads)
        assertEquals(
            listOf(
                "adb_enabled" to false,
                "adb_wifi_enabled" to false,
                "development_settings_enabled" to false,
            ),
            gateway.writeLog,
        )

        val noopResult = controller.disableDebuggingForRule(turnOffDevOptions = true)
        assertTrue(noopResult != null && !noopResult.changed)
        assertEquals(3, gateway.writeLog.size)
    }

    @Test
    fun `disableDebuggingForRule skips redundant writes for flags that are already off`() {
        val devAndUsbOnlyGateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = false,
        )
        val devAndUsbResult = DevSettingsController(devAndUsbOnlyGateway).disableDebuggingForRule(turnOffDevOptions = true)
        assertTrue(devAndUsbResult != null && devAndUsbResult.changed)
        assertEquals(
            listOf(
                "adb_enabled" to false,
                "development_settings_enabled" to false,
            ),
            devAndUsbOnlyGateway.writeLog,
        )

        val devOnlyGateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = false,
            wirelessAdb = false,
        )
        val devOnlyResult = DevSettingsController(devOnlyGateway).disableDebuggingForRule(turnOffDevOptions = true)
        assertTrue(devOnlyResult != null && devOnlyResult.changed)
        assertEquals(
            listOf(
                "development_settings_enabled" to false,
            ),
            devOnlyGateway.writeLog,
        )
    }

    @Test
    fun `disableDebuggingForRule preserves dev options when turnOffDevOptions is false and returns null if blocked or unprivileged`() {
        val gateway = FakeSettingsGateway(
            supportsWirelessAdb = true,
            hasPermission = true,
            devOptions = true,
            adb = true,
            wirelessAdb = true,
        )
        val controller = DevSettingsController(gateway)

        val usbOnly = controller.disableDebuggingForRule(turnOffDevOptions = false)
        assertTrue(usbOnly != null && usbOnly.changed)
        assertTrue(usbOnly!!.prevDev && usbOnly.prevUsb && usbOnly.prevWifi)
        assertFalse(usbOnly.remainingUsb)
        assertTrue(usbOnly.anyDebugRemaining)
        assertTrue(gateway.devOptions)
        assertEquals(
            listOf(
                "adb_enabled" to false,
                "adb_wifi_enabled" to false,
            ),
            gateway.writeLog,
        )

        val blocked = DevSettingsController(
            FakeSettingsGateway(hasPermission = true, blockedByPolicy = true, devOptions = true, adb = true)
        )
        assertEquals(null, blocked.disableDebuggingForRule(turnOffDevOptions = true))

        val unprivileged = DevSettingsController(
            FakeSettingsGateway(hasPermission = false, blockedByPolicy = false, devOptions = true, adb = true)
        )
        assertEquals(null, unprivileged.disableDebuggingForRule(turnOffDevOptions = true))
    }

    @Test
    fun `syncKeepAwakeWithUsb defaults to USB_ONLY mask 2 migrates legacy mask 7 and avoids redundant writes`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            devOptions = true,
            adb = true,
            keepAwake = true,
            awakeMask = SettingsKeys.STAY_ON_MASK_ALL_CHARGERS,
        )
        val controller = DevSettingsController(gateway)

        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = true)
        assertEquals(SettingsKeys.STAY_ON_MASK_USB_ONLY, gateway.awakeMask)
        assertEquals(1, gateway.writeLog.size)

        // Calling again when mask already equals 2 skips writing.
        controller.syncKeepAwakeWithUsb(keepAwakeOnUsb = true, mode = KeepAwakeMode.USB_ONLY)
        assertEquals(1, gateway.writeLog.size)
        assertEquals(SettingsKeys.STAY_ON_MASK_USB_ONLY, gateway.awakeMask)
    }

    @Test
    fun `syncKeepAwakeWithUsb expands to AC plus USB during live USB-C PD ADB session and handles ALL_CHARGERS`() {
        val gateway = FakeSettingsGateway(
            hasPermission = true,
            devOptions = true,
            adb = true,
            awakeMask = 0,
        )
        val controller = DevSettingsController(gateway)

        controller.syncKeepAwakeWithUsb(
            keepAwakeOnUsb = true,
            mode = KeepAwakeMode.USB_ONLY,
            usbAdbOverAc = true,
        )
        assertEquals(SettingsKeys.STAY_ON_MASK_USB_AND_AC, gateway.awakeMask)

        controller.syncKeepAwakeWithUsb(
            keepAwakeOnUsb = true,
            mode = KeepAwakeMode.USB_ONLY,
            usbAdbOverAc = false,
        )
        assertEquals(SettingsKeys.STAY_ON_MASK_USB_ONLY, gateway.awakeMask)

        controller.syncKeepAwakeWithUsb(
            keepAwakeOnUsb = true,
            mode = KeepAwakeMode.ALL_CHARGERS,
            usbAdbOverAc = false,
        )
        assertEquals(SettingsKeys.STAY_ON_MASK_ALL_CHARGERS, gateway.awakeMask)
    }
}
