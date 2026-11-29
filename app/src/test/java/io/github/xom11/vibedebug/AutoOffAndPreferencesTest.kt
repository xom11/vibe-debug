package io.github.xom11.vibedebug

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.BatteryManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.xom11.vibedebug.data.AppPreferences
import io.github.xom11.vibedebug.data.AutoOffManager
import io.github.xom11.vibedebug.data.KeepAwakeMode
import io.github.xom11.vibedebug.data.ThemePreference
import io.github.xom11.vibedebug.data.UsbConnectionInspector
import io.github.xom11.vibedebug.rules.BootCompletedReceiver
import org.robolectric.Shadows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoOffAndPreferencesTest {

    private lateinit var context: Context
    private lateinit var prefs: AppPreferences
    private lateinit var autoOffManager: AutoOffManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("usb_debug_switch_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        prefs = AppPreferences(context)
        autoOffManager = AutoOffManager(context, prefs)
    }

    @Test
    fun `themePreference defaults to SYSTEM and resolves keys safely`() {
        assertEquals(ThemePreference.SYSTEM, prefs.themePreference)
        assertEquals(ThemePreference.SYSTEM, ThemePreference.fromKey(null))
        assertEquals(ThemePreference.SYSTEM, ThemePreference.fromKey("unknown"))
        assertEquals(ThemePreference.DARK, ThemePreference.fromKey("dark"))
        assertEquals(ThemePreference.LIGHT, ThemePreference.fromKey("light"))

        prefs.themePreference = ThemePreference.DARK
        assertEquals(ThemePreference.DARK, AppPreferences(context).themePreference)

        prefs.themePreference = ThemePreference.LIGHT
        assertEquals(ThemePreference.LIGHT, AppPreferences(context).themePreference)
    }

    @Test
    fun `safeLaunchPackages maintains deduplicated ordered list across reloads`() {
        assertTrue(prefs.safeLaunchPackages.isEmpty())

        prefs.addSafeLaunchPackage("com.VCB")
        prefs.addSafeLaunchPackage("com.vnid")
        prefs.addSafeLaunchPackage("com.VCB")
        prefs.addSafeLaunchPackage("   ")

        assertEquals(listOf("com.VCB", "com.vnid"), prefs.safeLaunchPackages)
        assertEquals(listOf("com.VCB", "com.vnid"), AppPreferences(context).safeLaunchPackages)

        prefs.removeSafeLaunchPackage("com.VCB")
        assertEquals(listOf("com.vnid"), AppPreferences(context).safeLaunchPackages)
    }

    @Test
    fun `addedQsTileKeys persists deduplicated state and notifies change listener`() {
        var notifications = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> notifications++ }
        prefs.registerChangeListener(listener)

        assertTrue(prefs.addedQsTileKeys.isEmpty())
        assertFalse(prefs.isQsTileAdded("usb_debug"))

        prefs.setQsTileAdded("usb_debug", true)
        assertTrue(prefs.isQsTileAdded("usb_debug"))
        assertEquals(setOf("usb_debug"), AppPreferences(context).addedQsTileKeys)
        assertEquals(1, notifications)

        // Setting the same value again should not re-notify listeners.
        prefs.setQsTileAdded("usb_debug", true)
        assertEquals(1, notifications)

        prefs.setQsTileAdded("wireless_debug", true)
        assertEquals(setOf("usb_debug", "wireless_debug"), AppPreferences(context).addedQsTileKeys)
        assertEquals(2, notifications)

        prefs.setQsTileAdded("usb_debug", false)
        assertFalse(AppPreferences(context).isQsTileAdded("usb_debug"))
        assertEquals(setOf("wireless_debug"), AppPreferences(context).addedQsTileKeys)
        assertEquals(3, notifications)

        prefs.unregisterChangeListener(listener)
    }

    @Test
    fun `autoOffMinutes validates supported presets and defaults to 30`() {
        assertFalse(prefs.autoOffEnabled)
        assertEquals(30, prefs.autoOffMinutes)

        prefs.autoOffMinutes = 15
        assertEquals(15, prefs.autoOffMinutes)

        prefs.autoOffMinutes = 60
        assertEquals(60, prefs.autoOffMinutes)

        prefs.autoOffMinutes = 999
        assertEquals(30, prefs.autoOffMinutes)
    }

    @Test
    fun `keepAwakeOnUsb defaults to false and persists across reloads`() {
        assertFalse(prefs.keepAwakeOnUsb)
        prefs.keepAwakeOnUsb = true
        assertTrue(AppPreferences(context).keepAwakeOnUsb)
        prefs.keepAwakeOnUsb = false
        assertFalse(AppPreferences(context).keepAwakeOnUsb)
    }

    @Test
    fun `keepAwakeMode defaults to USB_ONLY and resolves persisted keys safely`() {
        assertEquals(KeepAwakeMode.USB_ONLY, prefs.keepAwakeMode)
        assertEquals(KeepAwakeMode.USB_ONLY, KeepAwakeMode.fromKey(null))
        assertEquals(KeepAwakeMode.USB_ONLY, KeepAwakeMode.fromKey("unknown"))

        prefs.keepAwakeMode = KeepAwakeMode.ALL_CHARGERS
        assertEquals(KeepAwakeMode.ALL_CHARGERS, AppPreferences(context).keepAwakeMode)

        prefs.keepAwakeMode = KeepAwakeMode.USB_ONLY
        assertEquals(KeepAwakeMode.USB_ONLY, AppPreferences(context).keepAwakeMode)
    }

    @Test
    fun `UsbConnectionInspector distinguishes active USB ADB and AC charging combinations`() {
        assertFalse(UsbConnectionInspector.isUsbAdbConnected(null))
        assertFalse(UsbConnectionInspector.isAcPowered(null))

        val usbAdbIntent = Intent(UsbConnectionInspector.ACTION_USB_STATE).apply {
            putExtra(UsbConnectionInspector.EXTRA_CONNECTED, true)
            putExtra(UsbConnectionInspector.EXTRA_CONFIGURED, true)
            putExtra(UsbConnectionInspector.EXTRA_ADB, true)
        }
        assertTrue(UsbConnectionInspector.isUsbAdbConnected(usbAdbIntent))

        val mtpOnlyIntent = Intent(UsbConnectionInspector.ACTION_USB_STATE).apply {
            putExtra(UsbConnectionInspector.EXTRA_CONNECTED, true)
            putExtra(UsbConnectionInspector.EXTRA_CONFIGURED, true)
            putExtra(UsbConnectionInspector.EXTRA_ADB, false)
        }
        assertFalse(UsbConnectionInspector.isUsbAdbConnected(mtpOnlyIntent))

        val disconnectedIntent = Intent(UsbConnectionInspector.ACTION_USB_STATE).apply {
            putExtra(UsbConnectionInspector.EXTRA_CONNECTED, false)
            putExtra(UsbConnectionInspector.EXTRA_CONFIGURED, true)
            putExtra(UsbConnectionInspector.EXTRA_ADB, true)
        }
        assertFalse(UsbConnectionInspector.isUsbAdbConnected(disconnectedIntent))

        val acBattery = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(
            BatteryManager.EXTRA_PLUGGED,
            BatteryManager.BATTERY_PLUGGED_AC,
        )
        val usbBattery = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(
            BatteryManager.EXTRA_PLUGGED,
            BatteryManager.BATTERY_PLUGGED_USB,
        )
        assertTrue(UsbConnectionInspector.isAcPowered(acBattery))
        assertFalse(UsbConnectionInspector.isAcPowered(usbBattery))
    }

    @Test
    fun `AutoOffManager start remainingMinutes cancel and resync manage deadline cleanly`() {
        assertNull(autoOffManager.remainingMinutes())

        val beforeStart = System.currentTimeMillis()
        autoOffManager.start(30)
        assertTrue(prefs.autoOffTargetAtMs >= beforeStart + 30 * 60_000L)

        val remaining = autoOffManager.remainingMinutes(prefs.autoOffTargetAtMs - 15 * 60_000L)
        assertEquals(15, remaining)
        assertNull(autoOffManager.remainingMinutes(prefs.autoOffTargetAtMs))

        autoOffManager.resync(usbEnabled = true)
        assertNotNull(autoOffManager.remainingMinutes(prefs.autoOffTargetAtMs - 60_000L))

        autoOffManager.resync(usbEnabled = false)
        assertEquals(0L, prefs.autoOffTargetAtMs)
        assertNull(autoOffManager.remainingMinutes())

        autoOffManager.start(15)
        assertTrue(prefs.autoOffTargetAtMs > 0L)
        autoOffManager.cancel()
        assertEquals(0L, prefs.autoOffTargetAtMs)
        assertNull(autoOffManager.remainingMinutes())

        autoOffManager.start(0)
        assertEquals(0L, prefs.autoOffTargetAtMs)
    }

    @Test
    fun `AutoOffManager scheduleIfEnabled respects autoOffEnabled and USB state`() {
        prefs.autoOffEnabled = false
        prefs.autoOffMinutes = 15
        autoOffManager.scheduleIfEnabled(usbEnabled = true)
        assertEquals(0L, prefs.autoOffTargetAtMs)

        prefs.autoOffEnabled = true
        autoOffManager.scheduleIfEnabled(usbEnabled = true)
        assertTrue(prefs.autoOffTargetAtMs > System.currentTimeMillis())

        autoOffManager.scheduleIfEnabled(usbEnabled = false)
        assertEquals(0L, prefs.autoOffTargetAtMs)
    }

    @Test
    fun `clean launch strings stay generalized in English and localized in Vietnamese`() {
        val enConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale.ENGLISH)
        }
        val enContext = context.createConfigurationContext(enConfig)

        val enIds = listOf(
            R.string.section_safe_launch,
            R.string.safe_launch_desc,
            R.string.safe_launch_list_hint,
            R.string.badge_banking_suggested,
        )
        enIds.forEach { resId ->
            val value = enContext.getString(resId)
            assertTrue("Expected non-blank English string for $resId", value.isNotBlank())
            assertFalse(
                "English string $resId should not hardcode VNeID: $value",
                value.contains("VNeID", ignoreCase = true),
            )
        }

        val viConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale("vi"))
        }
        val viContext = context.createConfigurationContext(viConfig)
        assertEquals("Tắt gỡ lỗi & Mở app", viContext.getString(R.string.section_safe_launch))
        assertTrue(viContext.getString(R.string.safe_launch_desc).isNotBlank())
        assertTrue(viContext.getString(R.string.safe_launch_list_hint).isNotBlank())
        assertEquals("Gợi ý", viContext.getString(R.string.badge_banking_suggested))
    }

    @Test
    fun `remainingMinutes rounds up partial minutes until deadline expires`() {
        prefs.autoOffTargetAtMs = 100_000L
        assertEquals(1, autoOffManager.remainingMinutes(nowMs = 99_000L))
        assertEquals(1, autoOffManager.remainingMinutes(nowMs = 41_000L))
        assertEquals(1, autoOffManager.remainingMinutes(nowMs = 40_000L))
        assertEquals(2, autoOffManager.remainingMinutes(nowMs = 39_000L))
        assertNull(autoOffManager.remainingMinutes(nowMs = 100_000L))
    }

    @Test
    fun `BootCompletedReceiver resyncs or cancels AutoOffManager based on USB debugging state`() {
        Shadows.shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val receiver = BootCompletedReceiver()

        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)
        prefs.autoOffTargetAtMs = System.currentTimeMillis() + 20 * 60_000L
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(Shadows.shadowOf(alarmManager).nextScheduledAlarm)

        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(0L, AppPreferences(context).autoOffTargetAtMs)
    }
}
