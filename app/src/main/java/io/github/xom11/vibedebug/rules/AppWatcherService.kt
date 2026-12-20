package io.github.xom11.vibedebug.rules

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.xom11.vibedebug.MainActivity
import io.github.xom11.vibedebug.R
import io.github.xom11.vibedebug.data.AndroidSettingsGateway
import io.github.xom11.vibedebug.data.AppPreferences
import io.github.xom11.vibedebug.data.AutoOffManager
import io.github.xom11.vibedebug.data.DebugFlags
import io.github.xom11.vibedebug.data.DevSettingsController
import io.github.xom11.vibedebug.data.GuardEvent
import io.github.xom11.vibedebug.data.KeepAwakeMode
import io.github.xom11.vibedebug.data.UsbConnectionInspector
import io.github.xom11.vibedebug.shortcut.QuickSurfaceHelper
import io.github.xom11.vibedebug.shortcut.SafeLaunchHelper

/**
 * Foreground service that polls foreground app transitions on a background thread
 * while the screen is interactive, disabling and restoring debugging for listed apps.
 */
class AppWatcherService : Service() {

    private lateinit var prefs: AppPreferences
    private lateinit var gateway: AndroidSettingsGateway
    private lateinit var controller: DevSettingsController
    private lateinit var detector: AndroidForegroundAppDetector
    internal lateinit var engine: AppRuleEngine

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var usbStateReceiver: BroadcastReceiver? = null
    private var settingsObserver: ContentObserver? = null
    private var lastNotificationSignature: String? = null
    @Volatile
    private var destroyed = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            val startUptime = SystemClock.uptimeMillis()
            val keepRunning = runCatching { engine.poll() }
                .onFailure { prefs.guardLog.record(GuardEvent.POLL_FAILED) }
                .getOrDefault(false)
            updateNotificationIfNeeded()
            if (!keepRunning && !shouldRun(applicationContext)) {
                stopSelf()
                return
            }
            if (!destroyed && detector.isScreenInteractive()) {
                val elapsed = (SystemClock.uptimeMillis() - startUptime).coerceAtLeast(0L)
                val delay = (engine.nextPollDelayMs() - elapsed).coerceAtLeast(MIN_POST_DELAY_MS)
                workerHandler?.postDelayed(this, delay)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        val appContext = applicationContext
        prefs = AppPreferences(appContext)
        gateway = AndroidSettingsGateway(appContext)
        controller = DevSettingsController(gateway)
        detector = AndroidForegroundAppDetector(appContext)
        engine = AppRuleEngine(
            prefs = prefs,
            controller = controller,
            detector = detector,
            autoOffManager = AutoOffManager(appContext, prefs),
            isUsbAdbOverAc = { isUsbAdbOverAcActive(appContext) },
            onSurfaceSync = {
                val handler = workerHandler
                if (handler != null) {
                    handler.post {
                        if (!destroyed) QuickSurfaceHelper.syncAllSurfaces(appContext)
                    }
                } else {
                    QuickSurfaceHelper.syncAllSurfaces(appContext)
                }
            },
        )

        ensureNotificationChannel()
        if (!startForegroundCompat(buildNotification())) {
            stopSelf()
            return
        }

        val pendingPkg = pendingSafeLaunchPackage
        val pendingAt = pendingSafeLaunchAtMs
        pendingSafeLaunchPackage = null
        pendingSafeLaunchAtMs = 0L
        if (pendingPkg != null && System.currentTimeMillis() - pendingAt <= AppRuleEngine.SAFE_LAUNCH_GRACE_MS) {
            engine.markLaunchedFromUi(pendingPkg, pendingAt)
        }

        workerThread = HandlerThread("VibeDebugAppWatcher", Process.THREAD_PRIORITY_FOREGROUND).apply {
            start()
            workerHandler = Handler(looper)
        }

        val observer = object : ContentObserver(workerHandler) {
            override fun onChange(selfChange: Boolean) {
                if (destroyed) return
                val debugOn = engine.onExternalSettingsChanged()
                updateNotificationIfNeeded()
                if (debugOn && detector.isScreenInteractive()) {
                    scheduleImmediatePoll()
                }
            }
        }
        gateway.registerObserver(observer)
        settingsObserver = observer

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        workerHandler?.removeCallbacks(pollRunnable)
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        scheduleImmediatePoll()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = receiver

        val usbReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                val action = { syncKeepAwakeForUsb(intent) }
                workerHandler?.post(action) ?: action()
            }
        }
        val usbFilter = IntentFilter().apply {
            addAction(UsbConnectionInspector.ACTION_USB_STATE)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, usbFilter, ContextCompat.RECEIVER_EXPORTED)
        usbStateReceiver = usbReceiver

        prefs.guardLog.record(GuardEvent.START)
        activeInstance = this
        workerHandler?.post { syncKeepAwakeForUsb(null) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startForegroundCompat(buildNotification())) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP_WATCHER) {
            prefs.autoAppRulesEnabled = false
            workerHandler?.removeCallbacks(pollRunnable)
            engine.releaseHoldOnStop()
            QuickSurfaceHelper.syncAllSurfaces(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RESTORE_NOW) {
            engine.restoreHeldState()
            updateNotificationIfNeeded()
            if (!shouldRun(applicationContext)) {
                stopSelf()
                return START_NOT_STICKY
            }
            engine.invalidatePermissionCache()
            scheduleImmediatePoll()
            return START_STICKY
        }

        if (!shouldRun(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }

        engine.invalidatePermissionCache()
        scheduleImmediatePoll()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (activeInstance === this) {
            activeInstance = null
            prefs.guardLog.record(GuardEvent.STOP)
        }
        settingsObserver?.let { observer ->
            gateway.unregisterObserver(observer)
        }
        settingsObserver = null
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        screenReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        screenReceiver = null
        usbStateReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        usbStateReceiver = null
        if (::prefs.isInitialized && prefs.keepAwakeOnUsb && prefs.keepAwakeMode == KeepAwakeMode.USB_ONLY) {
            controller.syncKeepAwakeWithUsb(true, KeepAwakeMode.USB_ONLY, usbAdbOverAc = false)
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ensureNotificationChannel()
        updateNotificationIfNeeded()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleImmediatePoll() {
        val handler = workerHandler ?: return
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    internal fun awaitWorkerIdleForTest(timeoutMs: Long = 2_000L): Boolean {
        val handler = workerHandler ?: return true
        val latch = java.util.concurrent.CountDownLatch(1)
        if (!handler.post { latch.countDown() }) return false
        return latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun syncKeepAwakeForUsb(intent: Intent? = null) {
        if (destroyed || !prefs.keepAwakeOnUsb) return
        val usbAdbOverAc = if (intent?.action == Intent.ACTION_POWER_DISCONNECTED) {
            false
        } else {
            val usbIntent = intent?.takeIf { it.action == UsbConnectionInspector.ACTION_USB_STATE }
            UsbConnectionInspector.isUsbAdbOverAc(applicationContext, latestUsbState = usbIntent)
        }
        controller.syncKeepAwakeWithUsb(
            keepAwakeOnUsb = true,
            mode = prefs.keepAwakeMode,
            usbAdbOverAc = usbAdbOverAc,
        )
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        return runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            lastNotificationSignature = currentNotificationSignature()
        }.onFailure { prefs.guardLog.record(GuardEvent.START_FAILED) }.isSuccess
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val name = getString(R.string.watcher_notif_channel_name)
        val desc = getString(R.string.watcher_notif_channel_desc)
        val existing = manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)
        if (existing != null) {
            if (existing.name?.toString() != name || existing.description != desc) {
                existing.name = name
                existing.description = desc
                manager.createNotificationChannel(existing)
            }
            return
        }
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            name,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = desc
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun currentNotificationSignature(): String {
        val localeTags = resources.configuration.locales.toLanguageTags()
        return "${prefs.heldRulePackage}|${prefs.safeLaunchPackages.size}|${prefs.autoRestoreOnExit}|$localeTags"
    }

    private fun updateNotificationIfNeeded() {
        val sig = currentNotificationSignature()
        if (sig == lastNotificationSignature) return
        lastNotificationSignature = sig
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val (title, body) = resolveNotificationText(
            context = this,
            heldPkg = prefs.heldRulePackage,
            protectedCount = prefs.safeLaunchPackages.size,
            autoRestoreOnExit = prefs.autoRestoreOnExit,
        )

        val openAppIntent = Intent(applicationContext, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_TAB, "shortcuts")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(applicationContext, AppWatcherService::class.java).apply {
            action = ACTION_STOP_WATCHER
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_usb_debug)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (prefs.heldRulePackage.isNotEmpty()) {
            val restoreIntent = Intent(applicationContext, AppWatcherService::class.java).apply {
                action = ACTION_RESTORE_NOW
            }
            val restorePendingIntent = PendingIntent.getService(
                this,
                2,
                restoreIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.watcher_notif_action_restore), restorePendingIntent)
        }

        return builder
            .addAction(0, getString(R.string.watcher_notif_action_stop), stopPendingIntent)
            .build()
    }

    companion object {
        const val ACTION_STOP_WATCHER = "io.github.xom11.vibedebug.ACTION_STOP_WATCHER"
        const val ACTION_RESTORE_NOW = "io.github.xom11.vibedebug.ACTION_RESTORE_NOW"
        const val NOTIFICATION_CHANNEL_ID = "vibe_debug_app_rules"
        const val NOTIFICATION_ID = 2001
        private const val MIN_POST_DELAY_MS = 5L

        @Volatile
        private var activeInstance: AppWatcherService? = null
        @Volatile
        private var pendingSafeLaunchPackage: String? = null
        @Volatile
        private var pendingSafeLaunchAtMs: Long = 0L

        fun shouldRun(context: Context): Boolean {
            val appContext = context.applicationContext ?: context
            val prefs = AppPreferences(appContext)
            if (!prefs.autoAppRulesEnabled || prefs.safeLaunchPackages.isEmpty()) return false
            val controller = DevSettingsController(AndroidSettingsGateway(appContext))
            val state = controller.readState()
            val blocked = when {
                state.blockedByPolicy -> GuardEvent.POLICY
                !controller.hasWritePermission() -> GuardEvent.NO_WRITE
                !AndroidForegroundAppDetector(appContext).hasUsageAccess() -> GuardEvent.NO_USAGE
                else -> return true
            }
            prefs.guardLog.record(blocked, DebugFlags(state))
            return false
        }

        fun sync(context: Context) {
            val appContext = context.applicationContext ?: context
            val serviceIntent = Intent(appContext, AppWatcherService::class.java)
            if (shouldRun(appContext)) {
                runCatching {
                    ContextCompat.startForegroundService(appContext, serviceIntent)
                }.onFailure { AppPreferences(appContext).guardLog.record(GuardEvent.START_FAILED) }
            } else {
                runCatching {
                    appContext.stopService(serviceIntent)
                }
            }
        }

        fun onSafeLaunch(packageName: String) {
            val instance = activeInstance
            if (instance != null) {
                instance.engine.markLaunchedFromUi(packageName)
            } else {
                pendingSafeLaunchPackage = packageName
                pendingSafeLaunchAtMs = System.currentTimeMillis()
            }
        }

        fun isUsbAdbOverAcActive(context: Context): Boolean =
            activeInstance != null && UsbConnectionInspector.isUsbAdbOverAc(context)

        internal fun resolveNotificationText(
            context: Context,
            heldPkg: String,
            protectedCount: Int,
            autoRestoreOnExit: Boolean,
        ): Pair<String, String> {
            return if (heldPkg.isNotEmpty()) {
                val appCtx = context.applicationContext ?: context
                val label = SafeLaunchHelper.getAppLabel(appCtx, heldPkg)
                val title = context.getString(R.string.watcher_notif_holding_title, label)
                val body = context.getString(
                    if (autoRestoreOnExit) R.string.watcher_notif_holding_restore_body
                    else R.string.watcher_notif_holding_stay_off_body
                )
                title to body
            } else {
                val title = context.resources.getQuantityString(
                    R.plurals.watcher_notif_watching_title,
                    protectedCount,
                    protectedCount,
                )
                val body = context.getString(R.string.watcher_notif_watching_body)
                title to body
            }
        }
    }
}

/** Re-syncs [AppWatcherService] on device boot or app update if the user enabled auto rules. */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val appContext = context.applicationContext ?: context
            val prefs = AppPreferences(appContext)
            val controller = DevSettingsController(AndroidSettingsGateway(appContext))
            val state = controller.readState()
            AutoOffManager(appContext, prefs).resync(state.adbEnabled)
            controller.syncKeepAwakeWithUsb(
                keepAwakeOnUsb = prefs.keepAwakeOnUsb,
                mode = prefs.keepAwakeMode,
                usbAdbOverAc = AppWatcherService.isUsbAdbOverAcActive(appContext),
            )
            QuickSurfaceHelper.syncAllSurfaces(appContext)
            if (AppWatcherService.shouldRun(appContext)) {
                AppWatcherService.sync(appContext)
            }
        }
    }
}
