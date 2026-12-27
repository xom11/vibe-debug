package io.github.xom11.vibedebug

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.xom11.vibedebug.data.AppPreferences
import io.github.xom11.vibedebug.data.AppRuleMode
import io.github.xom11.vibedebug.data.DevSettingsController
import io.github.xom11.vibedebug.data.GuardEvent
import io.github.xom11.vibedebug.data.GuardLog
import io.github.xom11.vibedebug.data.KeepAwakeMode
import io.github.xom11.vibedebug.data.SettingsGateway
import io.github.xom11.vibedebug.data.SettingsKeys
import io.github.xom11.vibedebug.data.UsbConnectionInspector
import io.github.xom11.vibedebug.rules.AppRuleEngine
import io.github.xom11.vibedebug.rules.AppWatcherService
import io.github.xom11.vibedebug.rules.DimWakeLockHandle
import io.github.xom11.vibedebug.rules.ForegroundAppDetector
import io.github.xom11.vibedebug.rules.ForegroundEventsSnapshot
import io.github.xom11.vibedebug.rules.WirelessKeepAwakeController
import io.github.xom11.vibedebug.shortcut.SafeLaunchHelper
import io.github.xom11.vibedebug.shortcut.SafeLaunchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppRuleEngineTest {

    private class FakeSettingsGateway(
        override var supportsWirelessAdb: Boolean = true,
        var hasPermission: Boolean = true,
        var devOptions: Boolean = true,
        var adb: Boolean = true,
        var wirelessAdb: Boolean = true,
        var keepAwake: Boolean = false,
        var blockedByPolicy: Boolean = false,
        var wifiEnabled: Boolean = true,
        var screenOffTimeout: Int = 30_000,
    ) : SettingsGateway {
        override fun hasWriteSecureSettings(): Boolean = hasPermission
        override fun isDevOptionsEnabled(): Boolean = devOptions
        override fun isAdbEnabled(): Boolean = adb
        override fun isWirelessAdbEnabled(): Boolean = wirelessAdb
        override fun isKeepAwakeEnabled(): Boolean = keepAwake
        override fun isWifiEnabled(): Boolean = wifiEnabled
        override fun isDebuggingBlockedByPolicy(): Boolean = blockedByPolicy
        override fun getScreenOffTimeoutMs(): Int = screenOffTimeout

        override fun putDevOptionsEnabled(enabled: Boolean): Boolean {
            if (!hasPermission) return false
            devOptions = enabled
            return true
        }

        override fun putAdbEnabled(enabled: Boolean): Boolean {
            if (!hasPermission) return false
            adb = enabled
            return true
        }

        override fun putWirelessAdbEnabled(enabled: Boolean): Boolean {
            if (!hasPermission || !supportsWirelessAdb) return false
            wirelessAdb = enabled
            return true
        }

        override fun putKeepAwakeEnabled(enabled: Boolean): Boolean {
            if (!hasPermission) return false
            keepAwake = enabled
            return true
        }
    }

    private class FakeForegroundDetector(
        var usageAccess: Boolean = true,
        var screenInteractive: Boolean = true,
        var keyguardLocked: Boolean = false,
        var launcherPkg: String? = null,
    ) : ForegroundAppDetector {
        private enum class FakeEventKind {
            RESUMED,
            STOPPED,
            PAUSED,
            SHORTCUT_INVOCATION,
            BUCKET_ACTIVE,
        }

        private data class FakeEvent(
            val ts: Long,
            val packageName: String,
            val className: String?,
            val kind: FakeEventKind,
        )

        private val eventTimeline = mutableListOf<FakeEvent>()

        fun emit(timestampMs: Long, packageName: String, className: String? = null) {
            eventTimeline += FakeEvent(timestampMs, packageName, className, FakeEventKind.RESUMED)
        }

        fun emitStopped(timestampMs: Long, packageName: String, className: String? = null) {
            eventTimeline += FakeEvent(timestampMs, packageName, className, FakeEventKind.STOPPED)
        }

        fun emitPaused(timestampMs: Long, packageName: String, className: String? = null) {
            eventTimeline += FakeEvent(timestampMs, packageName, className, FakeEventKind.PAUSED)
        }

        fun emitShortcutInvocation(timestampMs: Long, packageName: String) {
            eventTimeline += FakeEvent(timestampMs, packageName, null, FakeEventKind.SHORTCUT_INVOCATION)
        }

        fun emitBucketActive(timestampMs: Long, packageName: String) {
            eventTimeline += FakeEvent(timestampMs, packageName, null, FakeEventKind.BUCKET_ACTIVE)
        }

        override fun hasUsageAccess(): Boolean = usageAccess

        override fun isScreenInteractive(): Boolean = screenInteractive

        override fun isKeyguardLocked(): Boolean = keyguardLocked

        override fun getDefaultLauncherPackage(): String? = launcherPkg

        override fun queryForegroundEvents(
            fromMs: Long,
            toMs: Long,
            transientPackages: Set<String>
        ): ForegroundEventsSnapshot {
            val windowEvents = eventTimeline.filter { it.ts in fromMs..toMs }
            val maxEventTs = windowEvents.maxOfOrNull { it.ts } ?: 0L
            var latestResumedPackage: String? = null
            var latestResumedClassName: String? = null
            var latestResumedAtMs = 0L
            var latestStoppedPackage: String? = null
            var latestStoppedClassName: String? = null
            var latestStoppedAtMs = 0L
            var latestPausedPackage: String? = null
            var latestPausedAtMs = 0L
            var latestEarlyTriggerPackage: String? = null
            var latestEarlyTriggerAtMs = 0L
            var latestBucketActivePackage: String? = null
            var latestBucketActiveAtMs = 0L
            var transientResumedAtMs = 0L

            for (ev in windowEvents) {
                when (ev.kind) {
                    FakeEventKind.RESUMED -> {
                        if (ev.packageName in transientPackages) {
                            if (ev.ts > transientResumedAtMs) {
                                transientResumedAtMs = ev.ts
                            }
                        } else if (ev.ts >= latestResumedAtMs) {
                            latestResumedPackage = ev.packageName
                            latestResumedClassName = ev.className
                            latestResumedAtMs = ev.ts
                        }
                    }
                    FakeEventKind.STOPPED -> {
                        if (ev.packageName !in transientPackages && ev.ts >= latestStoppedAtMs) {
                            latestStoppedPackage = ev.packageName
                            latestStoppedClassName = ev.className
                            latestStoppedAtMs = ev.ts
                        }
                    }
                    FakeEventKind.PAUSED -> {
                        if (ev.packageName !in transientPackages && ev.ts >= latestPausedAtMs) {
                            latestPausedPackage = ev.packageName
                            latestPausedAtMs = ev.ts
                        }
                    }
                    FakeEventKind.SHORTCUT_INVOCATION -> {
                        if (ev.packageName !in transientPackages && ev.ts >= latestEarlyTriggerAtMs) {
                            latestEarlyTriggerPackage = ev.packageName
                            latestEarlyTriggerAtMs = ev.ts
                        }
                    }
                    FakeEventKind.BUCKET_ACTIVE -> {
                        if (ev.packageName !in transientPackages && ev.ts >= latestBucketActiveAtMs) {
                            latestBucketActivePackage = ev.packageName
                            latestBucketActiveAtMs = ev.ts
                        }
                    }
                }
            }
            return ForegroundEventsSnapshot(
                latestResumedPackage = latestResumedPackage,
                latestResumedClassName = latestResumedClassName,
                latestResumedAtMs = latestResumedAtMs,
                latestStoppedPackage = latestStoppedPackage,
                latestStoppedClassName = latestStoppedClassName,
                latestStoppedAtMs = latestStoppedAtMs,
                latestPausedPackage = latestPausedPackage,
                latestPausedAtMs = latestPausedAtMs,
                latestEarlyTriggerPackage = latestEarlyTriggerPackage,
                latestEarlyTriggerAtMs = latestEarlyTriggerAtMs,
                latestBucketActivePackage = latestBucketActivePackage,
                latestBucketActiveAtMs = latestBucketActiveAtMs,
                transientResumedAtMs = transientResumedAtMs,
                maxEventTs = maxEventTs,
            )
        }
    }

    private lateinit var context: Context
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("usb_debug_switch_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        prefs = AppPreferences(context)
        prefs.guardLog.clear()
        prefs.guardLog.enabled = true
    }

    @Test
    fun `guard log stays bounded across instances and pausing never erases evidence`() {
        val log = prefs.guardLog
        log.record(GuardEvent.START)
        repeat(GuardLog.LIMIT) {
            log.record(if (it % 2 == 0) GuardEvent.RESTORE_PENDING else GuardEvent.RESTORE_CANCELLED)
        }
        log.enabled = false
        val reopened = GuardLog(context)
        assertFalse(reopened.enabled)
        reopened.record(GuardEvent.STOP)
        val entries = reopened.entries(context)
        assertEquals(GuardLog.LIMIT, entries.size)
        assertTrue(entries.first().contains(context.getString(R.string.guard_restore_cancelled)))
        assertTrue(entries.last().contains(context.getString(R.string.guard_restore_pending)))
        reopened.clear()
        assertTrue(log.entries(context).isEmpty())
        assertFalse(log.enabled)
    }

    @Test
    fun `repeated permission failures do not flood the log and recovery is visible`() {
        val detector = FakeForegroundDetector(usageAccess = false)
        val engine = AppRuleEngine(prefs, DevSettingsController(FakeSettingsGateway()), detector)
        prefs.autoAppRulesEnabled = true
        prefs.addSafeLaunchPackage("example.private")
        repeat(10) { assertFalse(engine.poll(100_000L + it * 20_000L)) }
        detector.usageAccess = true
        assertTrue(engine.poll(310_000L))
        val entries = prefs.guardLog.entries(context)
        assertEquals(2, entries.size)
        assertTrue(entries.first().contains(context.getString(R.string.guard_access_ok)))
        assertTrue(entries.last().contains(context.getString(R.string.guard_no_usage)))
    }

    @Test
    fun `guard reports partial restore from actual settings rather than a successful write`() {
        val gateway = FakeSettingsGateway()
        val engine = AppRuleEngine(prefs, DevSettingsController(gateway), FakeForegroundDetector())
        engine.applyRuleForPackage("example.private", AppRuleMode.DEV_OFF, recordHold = true)
        gateway.wifiEnabled = false
        assertTrue(engine.restoreHeldState())
        val entries = prefs.guardLog.entries(context)
        assertTrue(entries.first().contains(context.getString(R.string.guard_restore_failed)))
        assertTrue(entries.first().contains("0/0/0 -> 1/1/0"))
        assertTrue(entries.last().contains("1/1/1 -> 0/0/0"))
        assertFalse(entries.any { "example.private" in it })
    }

    @Test
    fun `DEV_OFF rule disables dev options and debugging on entry then restores after 8s exit delay`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = true)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        var surfaceSyncs = 0
        val engine = AppRuleEngine(prefs, controller, detector, onSurfaceSync = { surfaceSyncs++ })

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.setAppRuleMode("com.vietinbank.ipay", AppRuleMode.DEV_OFF)
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.android.launcher")
        assertTrue(engine.poll(nowMs = 100_100L))
        assertTrue(gateway.devOptions && gateway.adb && gateway.wirelessAdb)

        // User taps regular VietinBank icon -> engine turns everything off & holds state.
        detector.emit(101_000L, "com.vietinbank.ipay")
        assertTrue(engine.poll(nowMs = 101_200L))
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertFalse(gateway.wirelessAdb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
        assertTrue(prefs.heldDevOptions && prefs.heldUsbDebug && prefs.heldWirelessDebug)
        assertEquals(1, surfaceSyncs)

        // User leaves to home screen; should stay off before 8 seconds pass.
        detector.emit(105_000L, "com.android.launcher")
        assertTrue(engine.poll(nowMs = 105_200L))
        assertTrue(engine.poll(nowMs = 112_900L))
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)

        // Once 8_000 ms have passed since starting the countdown, flags restore cleanly.
        assertTrue(engine.poll(nowMs = 113_300L))
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
        assertTrue(gateway.wirelessAdb)
        assertEquals("", prefs.heldRulePackage)
        assertFalse(prefs.heldDevOptions)
        assertEquals(2, surfaceSyncs)
    }

    @Test
    fun `poll always disables Developer Options and debugging even if legacy USB_OFF mode is saved`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = true)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.VCB")
        prefs.setAppRuleMode("com.VCB", AppRuleMode.USB_OFF)
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(200_000L, "com.VCB")
        assertTrue(engine.poll(nowMs = 200_100L))
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertFalse(gateway.wirelessAdb)
        assertTrue(prefs.heldDevOptions)
        assertTrue(prefs.heldUsbDebug)
        assertTrue(prefs.heldWirelessDebug)

        detector.emit(202_000L, "com.android.launcher")
        assertTrue(engine.poll(nowMs = 202_100L))
        assertTrue(engine.poll(nowMs = 210_200L))
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
        assertTrue(gateway.wirelessAdb)
    }

    @Test
    fun `transient system overlays do not trigger restore while protected app is open`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(300_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 300_100L)
        assertFalse(gateway.devOptions)

        // Biometric prompt / notification shade / permission controller appears for > 15s.
        detector.emit(301_000L, "com.android.systemui")
        detector.emit(305_000L, "com.oplus.securitypermission")
        engine.poll(nowMs = 306_000L)
        engine.poll(nowMs = 320_000L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    @Test
    fun `quick OTP hop under 8s cancels restore countdown when returning to listed app`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(400_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 400_100L)
        assertFalse(gateway.devOptions)

        // Hop to SMS / Authenticator for 4 seconds to grab OTP, then return.
        detector.emit(401_000L, "com.google.android.apps.messaging")
        engine.poll(nowMs = 401_200L)
        engine.poll(nowMs = 405_000L)
        assertFalse(gateway.devOptions)

        detector.emit(405_500L, "com.vietinbank.ipay")
        engine.poll(nowMs = 405_700L)
        // Stay inside banking app for another 15s — must remain off continuously.
        engine.poll(nowMs = 420_000L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
        val entries = prefs.guardLog.entries(context)
        assertTrue(entries.first().contains(context.getString(R.string.guard_restore_cancelled)))
        assertTrue(entries[1].contains(context.getString(R.string.guard_restore_pending)))
        assertFalse(entries.any { "vietinbank" in it || "messaging" in it })
    }

    @Test
    fun `autoRestoreOnExit false keeps hold for manual notification restore without auto-restoring on exit`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = true)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false

        detector.emit(500_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 500_100L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
        assertTrue(prefs.heldDevOptions && prefs.heldUsbDebug && prefs.heldWirelessDebug)

        detector.emit(502_000L, "com.android.launcher")
        engine.poll(nowMs = 502_100L)
        engine.poll(nowMs = 515_000L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)

        // Tapping Restore in notification restores saved flags and clears the hold.
        assertTrue(engine.restoreHeldState())
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
        assertTrue(gateway.wirelessAdb)
        assertEquals("", prefs.heldRulePackage)

        // Stopping the watcher while autoRestoreOnExit is false clears hold without restoring.
        detector.emit(520_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 520_100L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
        engine.releaseHoldOnStop()
        assertFalse(gateway.devOptions)
        assertEquals("", prefs.heldRulePackage)
    }

    @Test
    fun `AppPreferences persists auto rules state per-app modes and hold cleanup`() {
        assertTrue(prefs.autoAppRulesEnabled)
        assertTrue(prefs.autoRestoreOnExit)
        assertEquals(AppRuleMode.DEV_OFF, prefs.getAppRuleMode("com.vietinbank.ipay"))

        prefs.autoAppRulesEnabled = false
        assertFalse(AppPreferences(context).autoAppRulesEnabled)

        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false
        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.setAppRuleMode("com.vietinbank.ipay", AppRuleMode.USB_OFF)
        prefs.saveRuleHold("com.vietinbank.ipay", dev = false, usb = true, wifi = true)

        val reloaded = AppPreferences(context)
        assertTrue(reloaded.autoAppRulesEnabled)
        assertFalse(reloaded.autoRestoreOnExit)
        assertEquals(AppRuleMode.USB_OFF, reloaded.getAppRuleMode("com.vietinbank.ipay"))
        assertEquals("com.vietinbank.ipay", reloaded.heldRulePackage)
        assertFalse(reloaded.heldDevOptions)
        assertTrue(reloaded.heldUsbDebug)
        assertTrue(reloaded.heldWirelessDebug)

        reloaded.removeSafeLaunchPackage("com.vietinbank.ipay")
        assertEquals(AppRuleMode.DEV_OFF, AppPreferences(context).getAppRuleMode("com.vietinbank.ipay"))
        reloaded.addSafeLaunchPackages(listOf("com.VCB", "com.bhxhapp"))
        reloaded.setAppRuleMode("com.VCB", AppRuleMode.USB_OFF)
        reloaded.clearSafeLaunchPackages()
        assertTrue(AppPreferences(context).safeLaunchPackages.isEmpty())
        assertTrue(AppPreferences(context).appRuleModes.isEmpty())
        reloaded.clearRuleHold()
        assertEquals("", AppPreferences(context).heldRulePackage)
    }

    @Test
    fun `SafeLaunchHelper launchSafely always disables Developer Options and records hold when auto-restore active`() {
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Manifest.permission.PACKAGE_USAGE_STATS,
        )
        val appOps = context.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )

        val targetPkg = "com.vietinbank.ipay"
        val component = ComponentName(targetPkg, "$targetPkg.MainActivity")
        val shadowPm = Shadows.shadowOf(context.packageManager)
        shadowPm.addActivityIfNotPresent(component)
        shadowPm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
        )

        Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)

        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true
        prefs.addSafeLaunchPackage(targetPkg)
        prefs.setAppRuleMode(targetPkg, AppRuleMode.USB_OFF)

        val result = SafeLaunchHelper.launchSafely(context, targetPkg)
        assertEquals(SafeLaunchResult.LaunchedClean, result)
        assertEquals(0, Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1))
        assertEquals(0, Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1))
        assertEquals(targetPkg, prefs.heldRulePackage)
        assertTrue(prefs.heldDevOptions)
        assertTrue(prefs.heldUsbDebug)
    }

    @Test
    fun `AppWatcherService formats watching and holding notification text cleanly across locales`() {
        val enContext = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        )
        val viContext = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("vi")) }
        )

        val (enOneTitle, enOneBody) = AppWatcherService.resolveNotificationText(
            context = enContext,
            heldPkg = "",
            protectedCount = 1,
            autoRestoreOnExit = true,
        )
        assertEquals("Watching 1 protected app", enOneTitle)
        assertEquals(
            enContext.resources.getQuantityString(R.plurals.watcher_notif_watching_title, 1, 1),
            enOneTitle,
        )
        assertFalse(enOneTitle.contains("%"))
        assertFalse(enOneBody.contains("%"))

        val (enMultiTitle, enMultiBody) = AppWatcherService.resolveNotificationText(
            context = enContext,
            heldPkg = "",
            protectedCount = 3,
            autoRestoreOnExit = true,
        )
        assertEquals("Watching 3 protected apps", enMultiTitle)
        assertFalse(enMultiTitle.contains("%"))
        assertFalse(enMultiBody.contains("%"))

        // Zero and other non-one counts use the plural "other" form, as before the plurals migration.
        val (enZeroTitle, _) = AppWatcherService.resolveNotificationText(
            context = enContext,
            heldPkg = "",
            protectedCount = 0,
            autoRestoreOnExit = true,
        )
        assertEquals("Watching 0 protected apps", enZeroTitle)
        val (enTwoTitle, _) = AppWatcherService.resolveNotificationText(
            context = enContext,
            heldPkg = "",
            protectedCount = 2,
            autoRestoreOnExit = true,
        )
        assertEquals("Watching 2 protected apps", enTwoTitle)

        val (viOneTitle, viOneBody) = AppWatcherService.resolveNotificationText(
            context = viContext,
            heldPkg = "",
            protectedCount = 1,
            autoRestoreOnExit = true,
        )
        assertEquals("Đang canh 1 app tự tắt gỡ lỗi", viOneTitle)
        assertFalse(viOneTitle.contains("%"))
        assertFalse(viOneBody.contains("%"))

        val (viMultiTitle, viMultiBody) = AppWatcherService.resolveNotificationText(
            context = viContext,
            heldPkg = "",
            protectedCount = 3,
            autoRestoreOnExit = true,
        )
        assertEquals("Đang canh 3 app tự tắt gỡ lỗi", viMultiTitle)
        assertFalse(viMultiTitle.contains("%"))
        assertFalse(viMultiBody.contains("%"))

        val (enHoldTitle, enHoldRestoreBody) = AppWatcherService.resolveNotificationText(
            context = enContext,
            heldPkg = "com.vietinbank.ipay",
            protectedCount = 2,
            autoRestoreOnExit = true,
        )
        assertTrue(enHoldTitle.contains("com.vietinbank.ipay"))
        assertFalse(enHoldTitle.contains("%"))
        assertEquals(enContext.getString(R.string.watcher_notif_holding_restore_body), enHoldRestoreBody)

        val (viHoldTitle, viHoldStayOffBody) = AppWatcherService.resolveNotificationText(
            context = viContext,
            heldPkg = "com.vietinbank.ipay",
            protectedCount = 2,
            autoRestoreOnExit = false,
        )
        assertTrue(viHoldTitle.contains("com.vietinbank.ipay"))
        assertFalse(viHoldTitle.contains("%"))
        assertEquals(viContext.getString(R.string.watcher_notif_holding_stay_off_body), viHoldStayOffBody)
    }

    @Test
    fun `AppWatcherService posts foreground notification with formatted protected app count`() {
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Manifest.permission.PACKAGE_USAGE_STATS,
        )
        val appOps = context.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )

        prefs.autoAppRulesEnabled = true
        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.addSafeLaunchPackage("com.VCB")

        val serviceController = Robolectric.buildService(AppWatcherService::class.java)
            .create()
            .startCommand(0, 1)
        try {
            val service = serviceController.get()
            val notifManager = context.getSystemService(NotificationManager::class.java)
            val fgNotification = Shadows.shadowOf(service).lastForegroundNotification
                ?: Shadows.shadowOf(notifManager).getNotification(AppWatcherService.NOTIFICATION_ID)
            assertNotNull(fgNotification)

            val title = NotificationCompat.getContentTitle(fgNotification!!)?.toString().orEmpty()
            val body = NotificationCompat.getContentText(fgNotification)?.toString().orEmpty()
            assertTrue("Expected formatted app count in title: $title", title.contains("2"))
            assertFalse("Unexpected unformatted % in title: $title", title.contains("%"))
            assertFalse("Unexpected unformatted % in body: $body", body.contains("%"))
        } finally {
            serviceController.destroy()
        }
    }

    @Test
    fun `OEM biometric and permission overlays stay in TRANSIENT_PACKAGES without triggering restore`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(600_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 600_100L)
        assertFalse(gateway.devOptions)

        listOf(
            "com.lbe.security.miui",
            "com.miui.biometric",
            "com.vivo.permissionmanager",
            "com.vivo.fingerprintui",
            "com.oplus.biometrics",
            "com.oplus.securepay",
            "com.coloros.securepay",
            "com.samsung.android.samsungpass",
        ).forEachIndexed { idx, pkg ->
            val ts = 601_000L + idx * 3_000L
            detector.emit(ts, pkg)
            engine.poll(nowMs = ts + 100L)
        }
        engine.poll(nowMs = 630_000L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    @Test
    fun `poll recovers cleanly when wall clock jumps backward`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(500_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 500_100L)
        assertFalse(gateway.devOptions)

        // Clock jumps backward from 500s to 200s; launcher event should still be detected and restore after 8s.
        detector.emit(200_000L, "com.android.launcher")
        engine.poll(nowMs = 200_100L)
        assertFalse(gateway.devOptions)
        engine.poll(nowMs = 208_200L)
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
    }

    @Test
    fun `AppWatcherService onSafeLaunch queues pending package until service creates`() {
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Manifest.permission.PACKAGE_USAGE_STATS,
        )
        val appOps = context.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
        prefs.autoAppRulesEnabled = true
        prefs.addSafeLaunchPackage("com.vietinbank.ipay")

        AppWatcherService.onSafeLaunch("com.vietinbank.ipay")
        val serviceController = Robolectric.buildService(AppWatcherService::class.java)
            .create()
            .startCommand(0, 1)
        try {
            assertEquals("com.vietinbank.ipay", serviceController.get().engine.currentForegroundPackage())
        } finally {
            serviceController.destroy()
        }
    }

    @Test
    fun `warm re-entry into same package with newer ACTIVITY_RESUMED timestamp re-applies DEV_OFF`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        // Initial launch of banking app.
        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())

        // User exited without launcher ACTIVITY_RESUMED being captured and debugging was turned back ON.
        gateway.devOptions = true
        gateway.adb = true
        engine.onExternalSettingsChanged()

        // Same package warm-resumes from Recents with a fresh ACTIVITY_RESUMED timestamp.
        detector.emit(105_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 105_100L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    @Test
    fun `exit detected via class-matched ACTIVITY_STOPPED starts restore and triggers cleanly on warm resume`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)

        // User leaves banking app without launcher ACTIVITY_RESUMED event; only ACTIVITY_STOPPED arrives.
        detector.emitStopped(104_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 104_100L)
        assertNull(engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)

        // After 8s grace window, debugging restores cleanly.
        engine.poll(nowMs = 112_200L)
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)

        // Warm resuming the banking app from Recents re-disables debugging immediately.
        detector.emit(113_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 113_100L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
    }

    @Test
    fun `internal SplashActivity to MainActivity transition does not trigger exit or restore`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.SplashActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)

        detector.emit(100_500L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_600L)

        // SplashActivity finishes and stops while MainActivity stays foregrounded.
        detector.emitStopped(101_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.SplashActivity")
        engine.poll(nowMs = 101_100L)
        engine.poll(nowMs = 115_000L)

        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
    }

    @Test
    fun `transient overlay with ACTIVITY_STOPPED does not clear foreground or trigger restore`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)

        // OxygenOS payment shield / permission dialog pauses & stops MainActivity.
        detector.emit(101_000L, "com.oplus.securepay")
        detector.emitStopped(101_100L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 101_200L)
        engine.poll(nowMs = 115_000L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)

        // Also cover case where ACTIVITY_STOPPED precedes transient overlay within grace window in same poll.
        detector.emit(120_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 120_100L)
        detector.emitStopped(121_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        detector.emit(121_200L, "com.coloros.securepay")
        engine.poll(nowMs = 121_300L)
        engine.poll(nowMs = 135_000L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)
    }

    @Test
    fun `nextPollDelayMs adapts between fast armed holding and idle modes`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false

        // Armed & debug ON outside protected app -> 50ms fast polling.
        detector.emit(100_000L, "com.android.launcher")
        engine.poll(nowMs = 100_100L)
        assertEquals(AppRuleEngine.FAST_POLL_INTERVAL_MS, engine.nextPollDelayMs())

        // Inside protected app holding state & debug OFF -> 250ms holding polling.
        detector.emit(101_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 101_100L)
        assertEquals(AppRuleEngine.HOLDING_POLL_INTERVAL_MS, engine.nextPollDelayMs())

        // Idle: debug OFF & no hold -> 500ms idle polling.
        val idleGateway = FakeSettingsGateway(devOptions = false, adb = false, wirelessAdb = false)
        val idleEngine = AppRuleEngine(prefs, DevSettingsController(idleGateway), detector)
        prefs.clearRuleHold()
        detector.emit(102_000L, "com.android.launcher")
        idleEngine.poll(nowMs = 102_100L)
        assertEquals(AppRuleEngine.IDLE_POLL_INTERVAL_MS, idleEngine.nextPollDelayMs())
    }

    @Test
    fun `nextPollDelayMs keeps fast polling when debugging turns back ON while currentForeground is a protected app`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false

        detector.emit(100_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 100_100L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertEquals(AppRuleEngine.HOLDING_POLL_INTERVAL_MS, engine.nextPollDelayMs())

        gateway.devOptions = true
        gateway.adb = true
        assertTrue(engine.onExternalSettingsChanged())
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertEquals(AppRuleEngine.FAST_POLL_INTERVAL_MS, engine.nextPollDelayMs())
    }

    @Test
    fun `onExternalSettingsChanged clears stale hold and resumes fast polling when debugging turns back ON`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false

        detector.emit(100_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 100_100L)
        detector.emit(102_000L, "com.android.launcher")
        engine.poll(nowMs = 102_100L)
        assertEquals(AppRuleEngine.HOLDING_POLL_INTERVAL_MS, engine.nextPollDelayMs())
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)

        // User turns debugging back on via Quick Settings / Vibe Debug UI.
        gateway.devOptions = true
        gateway.adb = true
        assertTrue(engine.onExternalSettingsChanged())
        assertEquals("", prefs.heldRulePackage)
        assertEquals(AppRuleEngine.FAST_POLL_INTERVAL_MS, engine.nextPollDelayMs())
    }

    @Test
    fun `AppWatcherService shows Restore action while holding and restores flags on ACTION_RESTORE_NOW`() {
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Manifest.permission.PACKAGE_USAGE_STATS,
        )
        val appOps = context.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )

        Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = false
        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.saveRuleHold("com.vietinbank.ipay", dev = true, usb = true, wifi = false)

        val serviceController = Robolectric.buildService(AppWatcherService::class.java)
            .create()
            .startCommand(0, 1)
        try {
            val service = serviceController.get()
            val notifManager = context.getSystemService(NotificationManager::class.java)
            val initialNotif = Shadows.shadowOf(service).lastForegroundNotification
                ?: Shadows.shadowOf(notifManager).getNotification(AppWatcherService.NOTIFICATION_ID)
            assertNotNull(initialNotif)
            val restoreLabel = context.getString(R.string.watcher_notif_action_restore)
            assertTrue(initialNotif!!.actions.any { it.title?.toString() == restoreLabel })

            val restoreIntent = Intent(context, AppWatcherService::class.java).apply {
                action = AppWatcherService.ACTION_RESTORE_NOW
            }
            service.onStartCommand(restoreIntent, 0, 2)

            assertEquals(1, Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0))
            assertEquals(1, Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0))
            assertEquals("", prefs.heldRulePackage)
            assertFalse(Shadows.shadowOf(service).isStoppedBySelf)

            val updatedNotif = Shadows.shadowOf(notifManager).getNotification(AppWatcherService.NOTIFICATION_ID)
            assertNotNull(updatedNotif)
            assertFalse(updatedNotif!!.actions.any { it.title?.toString() == restoreLabel })
        } finally {
            serviceController.destroy()
        }
    }

    @Test
    fun `AppWatcherService temporarily expands stay_on from 2 to 3 during USB-C PD ADB session and reverts on disconnect and destroy`() {
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.WRITE_SECURE_SETTINGS,
            Manifest.permission.PACKAGE_USAGE_STATS,
            Manifest.permission.BROADCAST_STICKY,
        )
        val appOps = context.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )

        Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
        Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)
        Settings.Global.putInt(
            context.contentResolver,
            Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
            SettingsKeys.STAY_ON_MASK_ALL_CHARGERS,
        )
        prefs.autoAppRulesEnabled = true
        prefs.keepAwakeOnUsb = true
        prefs.keepAwakeMode = KeepAwakeMode.USB_ONLY
        prefs.addSafeLaunchPackage("com.vietinbank.ipay")

        val batteryAc = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(
            BatteryManager.EXTRA_PLUGGED,
            BatteryManager.BATTERY_PLUGGED_AC,
        )
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(batteryAc)

        val usbDisconnected = Intent(UsbConnectionInspector.ACTION_USB_STATE).apply {
            putExtra(UsbConnectionInspector.EXTRA_CONNECTED, false)
            putExtra(UsbConnectionInspector.EXTRA_CONFIGURED, false)
            putExtra(UsbConnectionInspector.EXTRA_ADB, false)
        }
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(usbDisconnected)

        val serviceController = Robolectric.buildService(AppWatcherService::class.java)
            .create()
            .startCommand(0, 1)
        val service = serviceController.get()
        try {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(service.awaitWorkerIdleForTest())
            // Migrates legacy mask 7 down to 2 when only wall AC / disconnected USB is present.
            assertEquals(
                SettingsKeys.STAY_ON_MASK_USB_ONLY,
                Settings.Global.getInt(context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0),
            )

            // Active USB-C PD laptop session: AC plugged + USB ADB connected & configured -> expands to 3.
            val usbAdbConnected = Intent(UsbConnectionInspector.ACTION_USB_STATE).apply {
                putExtra(UsbConnectionInspector.EXTRA_CONNECTED, true)
                putExtra(UsbConnectionInspector.EXTRA_CONFIGURED, true)
                putExtra(UsbConnectionInspector.EXTRA_ADB, true)
            }
            @Suppress("DEPRECATION")
            context.sendStickyBroadcast(usbAdbConnected)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(service.awaitWorkerIdleForTest())
            assertEquals(
                SettingsKeys.STAY_ON_MASK_USB_AND_AC,
                Settings.Global.getInt(context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0),
            )

            // Disconnecting USB drops mask immediately back to 2.
            @Suppress("DEPRECATION")
            context.sendStickyBroadcast(usbDisconnected)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(service.awaitWorkerIdleForTest())
            assertEquals(
                SettingsKeys.STAY_ON_MASK_USB_ONLY,
                Settings.Global.getInt(context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0),
            )

            // Re-establish 3 and verify onDestroy reverts 3 -> 2 cleanly.
            @Suppress("DEPRECATION")
            context.sendStickyBroadcast(usbAdbConnected)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(service.awaitWorkerIdleForTest())
            assertEquals(
                SettingsKeys.STAY_ON_MASK_USB_AND_AC,
                Settings.Global.getInt(context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0),
            )
        } finally {
            serviceController.destroy()
        }
        assertEquals(
            SettingsKeys.STAY_ON_MASK_USB_ONLY,
            Settings.Global.getInt(context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0),
        )
    }

    @Test
    fun `lock screen wake with ACTIVITY_STOPPED does not clear foreground or restore while keyguard is locked`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)

        // Screen locks -> system emits ACTIVITY_STOPPED while keyguard is locked.
        detector.keyguardLocked = true
        detector.emitStopped(101_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 101_100L)
        // Sitting on lock screen past 8s must NOT restore debugging.
        engine.poll(nowMs = 115_000L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)

        // User unlocks straight back into the banking app -> stays off continuously.
        detector.keyguardLocked = false
        detector.emit(116_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 116_050L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())
    }

    @Test
    fun `ACTIVITY_STOPPED within overlap window does not ping-pong resurrect stopped foreground`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())

        detector.emitStopped(100_500L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_600L)
        assertNull(engine.currentForegroundPackage())

        // Subsequent polls inside the 2s overlap window still see the older ACTIVITY_RESUMED (100_000L).
        engine.poll(nowMs = 100_800L)
        engine.poll(nowMs = 101_200L)
        assertNull(engine.currentForegroundPackage())
        assertFalse(gateway.devOptions)

        // After 8s exit countdown finishes, debugging restores cleanly.
        engine.poll(nowMs = 108_700L)
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
    }

    @Test
    fun `stale transient overlay beyond grace window does not block later ACTIVITY_STOPPED exit detection`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)

        // Earlier permission dialog overlay occurred at 101_000L.
        detector.emit(101_000L, "com.android.permissioncontroller")
        engine.poll(nowMs = 101_100L)
        assertEquals("com.vietinbank.ipay", engine.currentForegroundPackage())

        // 5 seconds later (> 1.5s grace), user genuinely leaves the banking app.
        detector.emitStopped(106_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 106_100L)
        assertNull(engine.currentForegroundPackage())

        engine.poll(nowMs = 114_200L)
        assertTrue(gateway.devOptions)
        assertTrue(gateway.adb)
    }

    @Test
    fun `OxygenOS and Android 15-16 transient packages stay ignored without triggering restore`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(200_000L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 200_100L)
        assertFalse(gateway.devOptions)

        listOf(
            "com.oplus.safecenter",
            "com.oplus.securitykeyboard",
            "com.oplus.pay",
            "com.oneplus.faceunlock",
            "com.oplus.exserviceui",
            "com.coloros.smartsidebar",
            "com.coloros.floatassistant",
            "com.android.nfc",
            "com.android.credentialmanager",
        ).forEachIndexed { idx, pkg ->
            val ts = 201_000L + idx * 2_500L
            detector.emit(ts, pkg)
            engine.poll(nowMs = ts + 100L)
        }

        engine.poll(nowMs = 230_000L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    @Test
    fun `ACTIVITY_PAUSED triggers 10ms transition burst and launcher foreground uses 20ms tier`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector(launcherPkg = "com.android.launcher")
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true

        // Launcher foreground -> 20ms tier.
        detector.emit(100_000L, "com.android.launcher")
        engine.poll(nowMs = 100_100L)
        assertEquals(AppRuleEngine.LAUNCHER_POLL_INTERVAL_MS, engine.nextPollDelayMs(nowMs = 100_100L))

        // Transition burst on ACTIVITY_PAUSED -> 10ms tier for 500ms, then back to 20ms on launcher.
        detector.emitPaused(101_000L, "com.android.launcher")
        engine.poll(nowMs = 101_010L)
        assertEquals(AppRuleEngine.BURST_POLL_INTERVAL_MS, engine.nextPollDelayMs(nowMs = 101_200L))
        assertEquals(AppRuleEngine.LAUNCHER_POLL_INTERVAL_MS, engine.nextPollDelayMs(nowMs = 101_600L))

        // Non-launcher third-party app with debug ON -> 50ms tier once burst expires.
        detector.emit(102_000L, "com.android.chrome")
        engine.poll(nowMs = 102_100L)
        assertEquals(AppRuleEngine.FAST_POLL_INTERVAL_MS, engine.nextPollDelayMs(nowMs = 102_100L))
    }

    @Test
    fun `SHORTCUT_INVOCATION disables debugging before ACTIVITY_RESUMED and ignores stale invocations`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = true)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector(launcherPkg = "com.android.launcher")
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        // Stale shortcut invocation (> EARLY_TRIGGER_MAX_AGE_MS old) must be ignored.
        detector.emitShortcutInvocation(90_000L, "com.vietinbank.ipay")
        detector.emit(95_000L, "com.android.launcher")
        engine.poll(nowMs = 95_100L)
        assertTrue(gateway.devOptions)

        // Fresh shortcut invocation turns debugging off BEFORE ACTIVITY_RESUMED arrives.
        detector.emitShortcutInvocation(100_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 100_020L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertFalse(gateway.wirelessAdb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)

        // Subsequent ACTIVITY_RESUMED keeps hold intact cleanly.
        detector.emit(100_080L, "com.vietinbank.ipay", "com.vietinbank.ipay.MainActivity")
        engine.poll(nowMs = 100_100L)
        assertFalse(gateway.devOptions)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    @Test
    fun `STANDBY_BUCKET_CHANGED ACTIVE correlated with ACTIVITY_PAUSED disables early while uncorrelated push does not`() {
        val gateway = FakeSettingsGateway(devOptions = true, adb = true, wirelessAdb = false)
        val controller = DevSettingsController(gateway)
        val detector = FakeForegroundDetector()
        val engine = AppRuleEngine(prefs, controller, detector)

        prefs.addSafeLaunchPackage("com.vietinbank.ipay")
        prefs.autoAppRulesEnabled = true
        prefs.autoRestoreOnExit = true

        detector.emit(100_000L, "com.android.chrome")
        engine.poll(nowMs = 100_100L)
        assertTrue(gateway.devOptions)

        // 1) Uncorrelated background bucket promotion (e.g. silent FCM push) -> must NOT turn off debugging.
        detector.emitBucketActive(105_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 105_020L)
        assertTrue(gateway.devOptions)
        engine.poll(nowMs = 106_000L)
        assertTrue(gateway.devOptions)
        assertEquals("", prefs.heldRulePackage)

        // 2) STANDBY_BUCKET_CHANGED(ACTIVE) followed closely by ACTIVITY_PAUSED(chrome) -> disables early.
        detector.emitBucketActive(110_000L, "com.vietinbank.ipay")
        engine.poll(nowMs = 110_010L)
        assertTrue(gateway.devOptions)
        detector.emitPaused(110_020L, "com.android.chrome")
        engine.poll(nowMs = 110_030L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)

        // Restore cleanly after EARLY_TRIGGER_GRACE_MS + RESTORE_DELAY_MS before testing reverse order.
        detector.emit(112_000L, "com.android.chrome")
        engine.poll(nowMs = 113_100L)
        engine.poll(nowMs = 121_200L)
        assertTrue(gateway.devOptions)

        // 3) ACTIVITY_PAUSED followed closely by STANDBY_BUCKET_CHANGED(ACTIVE) -> disables immediately.
        detector.emitPaused(125_000L, "com.android.chrome")
        engine.poll(nowMs = 125_010L)
        assertTrue(gateway.devOptions)
        detector.emitBucketActive(125_025L, "com.vietinbank.ipay")
        engine.poll(nowMs = 125_035L)
        assertFalse(gateway.devOptions)
        assertFalse(gateway.adb)
        assertEquals("com.vietinbank.ipay", prefs.heldRulePackage)
    }

    private class FakeDimWakeLockHandle : DimWakeLockHandle {
        override var isHeld: Boolean = false
        val acquiredTimeouts = mutableListOf<Long>()
        var releaseCount = 0

        override fun acquire(timeoutMs: Long) {
            isHeld = true
            acquiredTimeouts += timeoutMs
        }

        override fun release() {
            if (isHeld) {
                releaseCount++
            }
            isHeld = false
        }
    }

    @Test
    fun `WirelessKeepAwakeController acquires dim wake lock refreshes on activity and auto-releases when idle`() {
        val lock = FakeDimWakeLockHandle()
        val wireless = WirelessKeepAwakeController(lock)
        val screenTimeout = 120_000 // 2 min (OnePlus 12R default)
        val expectedIdle = WirelessKeepAwakeController.DEFAULT_IDLE_TIMEOUT_MS // 5 min

        // Starts holding dim wake lock with bounded idle timeout while wireless debugging is ON.
        assertTrue(wireless.sync(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = screenTimeout, nowMs = 10_000L))
        assertTrue(lock.isHeld)
        assertEquals(listOf(expectedIdle), lock.acquiredTimeouts)

        // Rapid activity within REFRESH_DEBOUNCE_MS does not spam wake lock acquisitions.
        assertTrue(wireless.onActivity(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = screenTimeout, activityAtMs = 20_000L, nowMs = 20_000L))
        assertEquals(1, lock.acquiredTimeouts.size)

        // Activity after debounce extends the deadline.
        assertTrue(wireless.onActivity(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = screenTimeout, activityAtMs = 50_000L, nowMs = 50_000L))
        assertEquals(2, lock.acquiredTimeouts.size)

        // Before idle deadline, lock stays held.
        assertTrue(wireless.onIdleTimeoutCheck(nowMs = 50_000L + expectedIdle - 1_000L))
        assertTrue(lock.isHeld)

        // Once session goes idle past deadline, dim wake lock releases so screen turns off automatically.
        assertFalse(wireless.onIdleTimeoutCheck(nowMs = 50_000L + expectedIdle))
        assertFalse(lock.isHeld)
        assertEquals(1, lock.releaseCount)

        // Re-syncing while still idle must NOT immediately re-acquire the lock.
        assertFalse(wireless.sync(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = screenTimeout, nowMs = 50_000L + expectedIdle + 5_000L))
        assertFalse(lock.isHeld)

        // Screen off + next screen on (or new debugging session) arms a fresh hold.
        wireless.onScreenOff()
        assertTrue(wireless.onScreenOn(armed = true, wirelessAdbEnabled = true, screenOffTimeoutMs = screenTimeout, nowMs = 600_000L))
        assertTrue(lock.isHeld)
        assertEquals(3, lock.acquiredTimeouts.size)
    }

    @Test
    fun `WirelessKeepAwakeController releases immediately when wireless debugging or keep-awake turns off or screen sleeps`() {
        val lock = FakeDimWakeLockHandle()
        val wireless = WirelessKeepAwakeController(lock)

        assertTrue(wireless.sync(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = 60_000, nowMs = 1_000L))
        assertTrue(lock.isHeld)

        // Wireless debugging turned off -> immediate release.
        assertFalse(wireless.sync(armed = true, wirelessAdbEnabled = false, screenInteractive = true, screenOffTimeoutMs = 60_000, nowMs = 2_000L))
        assertFalse(lock.isHeld)

        // Re-enable, then disarm keep-awake -> immediate release.
        assertTrue(wireless.sync(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = 60_000, nowMs = 3_000L))
        assertFalse(wireless.sync(armed = false, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = 60_000, nowMs = 4_000L))
        assertFalse(lock.isHeld)

        // Re-enable, then manual screen off -> immediate release.
        assertTrue(wireless.sync(armed = true, wirelessAdbEnabled = true, screenInteractive = true, screenOffTimeoutMs = 60_000, nowMs = 5_000L))
        wireless.onScreenOff()
        assertFalse(lock.isHeld)
    }

    @Test
    fun `WirelessKeepAwakeController computeIdleTimeoutMs guarantees dim grace past screen timeout and caps at max`() {
        assertEquals(WirelessKeepAwakeController.DEFAULT_IDLE_TIMEOUT_MS, WirelessKeepAwakeController.computeIdleTimeoutMs(30_000))
        assertEquals(WirelessKeepAwakeController.DEFAULT_IDLE_TIMEOUT_MS, WirelessKeepAwakeController.computeIdleTimeoutMs(120_000))
        assertEquals(8 * 60_000L, WirelessKeepAwakeController.computeIdleTimeoutMs(5 * 60_000))
        assertEquals(WirelessKeepAwakeController.MAX_IDLE_TIMEOUT_MS, WirelessKeepAwakeController.computeIdleTimeoutMs(20 * 60_000))
        // Corrupt / Int.MAX_VALUE timeout falls back safely instead of overflowing.
        assertEquals(WirelessKeepAwakeController.DEFAULT_IDLE_TIMEOUT_MS, WirelessKeepAwakeController.computeIdleTimeoutMs(Int.MAX_VALUE))
        assertEquals(WirelessKeepAwakeController.DEFAULT_IDLE_TIMEOUT_MS, WirelessKeepAwakeController.computeIdleTimeoutMs(-1))
    }

    @Test
    fun `AppWatcherService runs for wireless keep-awake even when App Guard is off and releases lock when wireless turns off`() {
        Shadows.shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 120_000)
        prefs.autoAppRulesEnabled = false
        prefs.safeLaunchPackages = emptyList()
        prefs.keepAwakeOnUsb = true

        assertFalse(AppWatcherService.shouldRunAppGuard(context))
        assertTrue(AppWatcherService.shouldRunWirelessKeepAwake(context))
        assertTrue(AppWatcherService.shouldRun(context))

        val serviceController = Robolectric.buildService(AppWatcherService::class.java)
        try {
            val service = serviceController.create().startCommand(0, 0).get()
            assertTrue(service.awaitWorkerIdleForTest())
            assertTrue(service.wirelessKeepAwake.isHolding())
            // Never mutates user's SCREEN_OFF_TIMEOUT.
            assertEquals(120_000, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT))

            // Turning off wireless debugging releases the dim wake lock cleanly.
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0)
            serviceController.startCommand(0, 1)
            assertTrue(service.awaitWorkerIdleForTest())
            assertFalse(service.wirelessKeepAwake.isHolding())
            assertFalse(AppWatcherService.shouldRun(context))
        } finally {
            serviceController.destroy()
        }
    }
}
