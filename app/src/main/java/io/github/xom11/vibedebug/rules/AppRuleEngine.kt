package io.github.xom11.vibedebug.rules

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import io.github.xom11.vibedebug.data.AppPreferences
import io.github.xom11.vibedebug.data.AppRuleMode
import io.github.xom11.vibedebug.data.AutoOffManager
import io.github.xom11.vibedebug.data.DevSettingsController
import io.github.xom11.vibedebug.model.DevState
import kotlin.math.abs

/** Snapshot of foreground/lifecycle usage events across a query window. */
data class ForegroundEventsSnapshot(
    val latestResumedPackage: String? = null,
    val latestResumedClassName: String? = null,
    val latestResumedAtMs: Long = 0L,
    val latestStoppedPackage: String? = null,
    val latestStoppedClassName: String? = null,
    val latestStoppedAtMs: Long = 0L,
    val transientResumedAtMs: Long = 0L,
    val maxEventTs: Long = 0L,
)

/** Queries device Usage Access state and foreground app transitions. */
interface ForegroundAppDetector {
    fun hasUsageAccess(): Boolean
    fun isScreenInteractive(): Boolean
    fun queryForegroundEvents(
        fromMs: Long,
        toMs: Long,
        transientPackages: Set<String>
    ): ForegroundEventsSnapshot
}

/** [ForegroundAppDetector] backed by Android [UsageStatsManager], [AppOpsManager], and [PowerManager]. */
class AndroidForegroundAppDetector(context: Context) : ForegroundAppDetector {

    private val appContext = context.applicationContext ?: context

    override fun hasUsageAccess(): Boolean {
        val ops = appContext.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appContext.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appContext.packageName
            )
        }
        if (mode == AppOpsManager.MODE_ALLOWED) return true
        if (mode != AppOpsManager.MODE_DEFAULT) return false
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.PACKAGE_USAGE_STATS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val usm = appContext.getSystemService(UsageStatsManager::class.java) ?: return false
        val now = System.currentTimeMillis()
        val fastFrom = (now - USAGE_PROBE_FAST_WINDOW_MS).coerceAtLeast(0L)
        if (queryLifecycleUsageEvents(usm, fastFrom, now)?.hasNextEvent() == true) {
            return true
        }
        val fallbackFrom = (now - USAGE_PROBE_FALLBACK_WINDOW_MS).coerceAtLeast(0L)
        val probe = runCatching { usm.queryEvents(fallbackFrom, now) }.getOrNull()
        return probe?.hasNextEvent() == true
    }

    override fun isScreenInteractive(): Boolean =
        appContext.getSystemService(PowerManager::class.java)?.isInteractive != false

    override fun queryForegroundEvents(
        fromMs: Long,
        toMs: Long,
        transientPackages: Set<String>
    ): ForegroundEventsSnapshot {
        val usm = appContext.getSystemService(UsageStatsManager::class.java)
            ?: return ForegroundEventsSnapshot()
        val resumedEventType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        val pausedEventType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_PAUSED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_BACKGROUND
        }
        val hasStoppedType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val events = queryLifecycleUsageEvents(usm, fromMs, toMs) ?: return ForegroundEventsSnapshot()

        val event = UsageEvents.Event()
        var latestResumedPackage: String? = null
        var latestResumedClassName: String? = null
        var latestResumedAtMs = 0L
        var latestStoppedPackage: String? = null
        var latestStoppedClassName: String? = null
        var latestStoppedAtMs = 0L
        var transientResumedAtMs = 0L
        var maxEventTs = 0L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val eventType = event.eventType
            val isLifecycleEvent = eventType == resumedEventType ||
                eventType == pausedEventType ||
                (hasStoppedType && eventType == UsageEvents.Event.ACTIVITY_STOPPED)
            if (!isLifecycleEvent) continue

            val ts = event.timeStamp
            if (ts > maxEventTs) {
                maxEventTs = ts
            }

            val pkg = event.packageName
            if (pkg.isNullOrBlank()) continue

            if (eventType == resumedEventType) {
                if (pkg in transientPackages) {
                    if (ts > transientResumedAtMs) {
                        transientResumedAtMs = ts
                    }
                } else if (ts >= latestResumedAtMs) {
                    latestResumedPackage = pkg
                    latestResumedClassName = event.className?.takeIf { it.isNotBlank() }
                    latestResumedAtMs = ts
                }
            } else if (hasStoppedType && eventType == UsageEvents.Event.ACTIVITY_STOPPED) {
                if (pkg !in transientPackages && ts >= latestStoppedAtMs) {
                    latestStoppedPackage = pkg
                    latestStoppedClassName = event.className?.takeIf { it.isNotBlank() }
                    latestStoppedAtMs = ts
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
            transientResumedAtMs = transientResumedAtMs,
            maxEventTs = maxEventTs,
        )
    }

    private fun queryLifecycleUsageEvents(
        usm: UsageStatsManager,
        fromMs: Long,
        toMs: Long,
    ): UsageEvents? {
        val resumedEventType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        val pausedEventType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_PAUSED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_BACKGROUND
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching {
                val query = UsageEventsQuery.Builder(fromMs, toMs)
                    .setEventTypes(
                        resumedEventType,
                        pausedEventType,
                        UsageEvents.Event.ACTIVITY_STOPPED,
                    )
                    .build()
                usm.queryEvents(query)
            }.getOrNull() ?: runCatching { usm.queryEvents(fromMs, toMs) }.getOrNull()
        } else {
            runCatching { usm.queryEvents(fromMs, toMs) }.getOrNull()
        }
    }

    private companion object {
        private const val USAGE_PROBE_FAST_WINDOW_MS = 10 * 60_000L
        private const val USAGE_PROBE_FALLBACK_WINDOW_MS = 24 * 60 * 60_000L
    }
}

/**
 * Watches foreground app transitions via [ForegroundAppDetector] so developer/debugging flags
 * are automatically turned off while a user-selected app is active and restored after leaving.
 */
class AppRuleEngine(
    private val prefs: AppPreferences,
    private val controller: DevSettingsController,
    private val detector: ForegroundAppDetector,
    private val autoOffManager: AutoOffManager? = null,
    private val onSurfaceSync: () -> Unit = {},
) {

    private var currentForeground: String? = null
    private var currentForegroundClass: String? = null
    private var lastEventTs: Long = 0L
    private var lastHandledResumedTs: Long = 0L
    private var lastTransientResumedTs: Long = 0L
    private var restoreDeadlineMs: Long = 0L
    private var suppressRestoreUntilMs: Long = 0L
    private var cachedUsageAccess: Boolean = false
    private var cachedHasWritePermission: Boolean = false
    private var cachedBlockedByPolicy: Boolean = false
    private var cachedAnyDebugEnabled: Boolean = true
    private var usageCheckedAtMs: Long? = null
    @Volatile
    private var isMutatingSettings: Boolean = false

    fun isWatcherConfigured(): Boolean =
        prefs.autoAppRulesEnabled &&
            prefs.safeLaunchPackages.isNotEmpty() &&
            controller.hasWritePermission() &&
            !controller.readState().blockedByPolicy

    @Synchronized
    fun poll(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!prefs.autoAppRulesEnabled || prefs.safeLaunchPackages.isEmpty()) return false
        if (!detector.isScreenInteractive()) return true

        if (lastEventTs > nowMs || lastHandledResumedTs > nowMs || lastTransientResumedTs > nowMs) {
            lastEventTs = 0L
            lastHandledResumedTs = 0L
            lastTransientResumedTs = 0L
        }
        val lastCheck = usageCheckedAtMs
        if (lastCheck == null || nowMs < lastCheck || nowMs - lastCheck >= USAGE_RECHECK_MS) {
            cachedHasWritePermission = controller.hasWritePermission()
            val state = controller.readState()
            cachedBlockedByPolicy = state.blockedByPolicy
            cachedAnyDebugEnabled = isAnyDebugEnabled(state)
            cachedUsageAccess = if (cachedHasWritePermission && !cachedBlockedByPolicy) {
                detector.hasUsageAccess()
            } else {
                false
            }
            usageCheckedAtMs = nowMs
        }
        if (!cachedHasWritePermission || cachedBlockedByPolicy || !cachedUsageAccess) return false

        val minLookback = (nowMs - INITIAL_LOOKBACK_MS).coerceAtLeast(0L)
        val fromMs = if (lastEventTs == 0L) {
            minLookback
        } else {
            (lastEventTs - QUERY_OVERLAP_MS).coerceAtLeast(minLookback)
        }
        val snapshot = detector.queryForegroundEvents(
            fromMs = fromMs,
            toMs = nowMs,
            transientPackages = TRANSIENT_PACKAGES
        )
        if (snapshot.maxEventTs > lastEventTs) {
            lastEventTs = snapshot.maxEventTs
        }
        if (snapshot.transientResumedAtMs > lastTransientResumedTs) {
            lastTransientResumedTs = snapshot.transientResumedAtMs
        }

        val previousFg = currentForeground
        val isNewResume = snapshot.latestResumedPackage != null &&
            (snapshot.latestResumedAtMs > lastHandledResumedTs || snapshot.latestResumedPackage != previousFg)
        if (isNewResume) {
            currentForeground = snapshot.latestResumedPackage
            currentForegroundClass = snapshot.latestResumedClassName
            if (snapshot.latestResumedAtMs > lastHandledResumedTs) {
                lastHandledResumedTs = snapshot.latestResumedAtMs
            }
        } else if (
            currentForeground != null &&
            snapshot.latestStoppedPackage == currentForeground &&
            snapshot.latestStoppedAtMs > lastHandledResumedTs
        ) {
            val matchesCurrentActivity = currentForegroundClass == null ||
                snapshot.latestStoppedClassName == currentForegroundClass
            val coveredByTransient = lastTransientResumedTs >= lastHandledResumedTs ||
                (snapshot.transientResumedAtMs > 0L &&
                    abs(snapshot.transientResumedAtMs - snapshot.latestStoppedAtMs) <= TRANSIENT_STOP_GRACE_MS)
            if (matchesCurrentActivity && !coveredByTransient) {
                currentForeground = null
                currentForegroundClass = null
            }
        }

        val fg = currentForeground
        val listedPackages = prefs.safeLaunchPackages.toSet()
        val inListedApp = fg != null && fg in listedPackages

        if (inListedApp && isNewResume) {
            restoreDeadlineMs = 0L
            applyRuleForPackage(
                pkg = fg,
                mode = AppRuleMode.DEV_OFF,
                recordHold = true,
            )
        }

        val hasHold = prefs.heldRulePackage.isNotEmpty()
        when {
            inListedApp -> restoreDeadlineMs = 0L
            !hasHold -> restoreDeadlineMs = 0L
            !prefs.autoRestoreOnExit -> restoreDeadlineMs = 0L // Keep hold saved for manual 1-tap Restore in notification
            nowMs < suppressRestoreUntilMs -> Unit
            restoreDeadlineMs == 0L -> restoreDeadlineMs = nowMs + RESTORE_DELAY_MS
            nowMs >= restoreDeadlineMs -> {
                restoreDeadlineMs = 0L
                restoreHeldState()
            }
        }
        return true
    }

    /** Turns off debugging according to [mode] and optionally persists pre-rule flags for restore. */
    @Synchronized
    fun applyRuleForPackage(
        pkg: String,
        mode: AppRuleMode,
        recordHold: Boolean
    ): Boolean {
        val state = controller.readState()
        if (state.blockedByPolicy || !controller.hasWritePermission()) return false

        val needsDisable = if (mode == AppRuleMode.DEV_OFF) {
            isAnyDebugEnabled(state)
        } else {
            state.adbEnabled || (state.supportsWirelessAdb && state.wirelessAdbEnabled)
        }
        if (!needsDisable) {
            if (!recordHold) {
                prefs.clearRuleHold()
            } else if (
                (prefs.heldDevOptions || prefs.heldUsbDebug || prefs.heldWirelessDebug) &&
                prefs.heldRulePackage != pkg
            ) {
                prefs.saveRuleHold(
                    pkg,
                    dev = prefs.heldDevOptions,
                    usb = prefs.heldUsbDebug,
                    wifi = prefs.heldWirelessDebug,
                )
            }
            cachedAnyDebugEnabled = isAnyDebugEnabled(state)
            return false
        }

        var dev = prefs.heldDevOptions
        var usb = prefs.heldUsbDebug
        var wifi = prefs.heldWirelessDebug
        var changed = false

        isMutatingSettings = true
        try {
            if (mode == AppRuleMode.DEV_OFF) {
                dev = dev || state.devOptionsEnabled
                usb = usb || state.adbEnabled
                wifi = wifi || (state.supportsWirelessAdb && state.wirelessAdbEnabled)
                changed = controller.setDeveloperOptions(false) || changed
            } else {
                if (state.adbEnabled) {
                    usb = true
                    changed = controller.setUsbDebugging(false) || changed
                }
                if (state.supportsWirelessAdb && state.wirelessAdbEnabled) {
                    wifi = true
                    changed = controller.setWirelessDebugging(false) || changed
                }
            }

            if (recordHold) {
                if (dev || usb || wifi) {
                    prefs.saveRuleHold(pkg, dev = dev, usb = usb, wifi = wifi)
                }
            } else {
                prefs.clearRuleHold()
            }

            if (changed) {
                val updated = controller.readState()
                cachedAnyDebugEnabled = isAnyDebugEnabled(updated)
                controller.syncKeepAwakeWithUsb(prefs.keepAwakeOnUsb)
                if (!updated.adbEnabled) {
                    autoOffManager?.cancel()
                }
                onSurfaceSync()
            } else {
                cachedAnyDebugEnabled = isAnyDebugEnabled(controller.readState())
            }
        } finally {
            isMutatingSettings = false
        }
        return changed
    }

    /** Restores only the debugging flags that were previously disabled by an app rule. */
    @Synchronized
    fun restoreHeldState(): Boolean {
        val heldPkg = prefs.heldRulePackage
        val dev = prefs.heldDevOptions
        val usb = prefs.heldUsbDebug
        val wifi = prefs.heldWirelessDebug
        prefs.clearRuleHold()
        if (heldPkg.isEmpty() || (!dev && !usb && !wifi)) return false

        val state = controller.readState()
        if (state.blockedByPolicy || !controller.hasWritePermission()) return false

        var changed = false
        isMutatingSettings = true
        try {
            if (dev && !controller.readState().devOptionsEnabled) {
                changed = controller.setDeveloperOptions(true) || changed
            }
            if (usb && !controller.readState().adbEnabled) {
                changed = controller.setUsbDebugging(true) || changed
            }
            if (wifi && controller.readState().supportsWirelessAdb && !controller.readState().wirelessAdbEnabled) {
                changed = controller.setWirelessDebugging(true) || changed
            }

            val updated = controller.readState()
            cachedAnyDebugEnabled = isAnyDebugEnabled(updated)
            if (changed) {
                controller.syncKeepAwakeWithUsb(prefs.keepAwakeOnUsb)
                autoOffManager?.scheduleIfEnabled(updated.adbEnabled)
                onSurfaceSync()
            }
        } finally {
            isMutatingSettings = false
        }
        return changed
    }

    @Synchronized
    internal fun currentForegroundPackage(): String? = currentForeground

    /** Marks [packageName] as launched via Safe Launch so restore waits during app startup. */
    @Synchronized
    fun markLaunchedFromUi(packageName: String, nowMs: Long = System.currentTimeMillis()) {
        currentForeground = packageName
        currentForegroundClass = null
        restoreDeadlineMs = 0L
        suppressRestoreUntilMs = nowMs + SAFE_LAUNCH_GRACE_MS
    }

    /** Invalidates cached permission/policy state so the next poll re-evaluates immediately. */
    @Synchronized
    fun invalidatePermissionCache() {
        usageCheckedAtMs = null
    }

    /**
     * Handles an external change to debug settings (outside [applyRuleForPackage]/[restoreHeldState]),
     * refreshing cached debug state and clearing any stale hold if debugging was turned back ON.
     */
    @Synchronized
    fun onExternalSettingsChanged(): Boolean {
        if (isMutatingSettings) return cachedAnyDebugEnabled
        val state = controller.readState()
        val debugOn = isAnyDebugEnabled(state)
        cachedBlockedByPolicy = state.blockedByPolicy
        cachedAnyDebugEnabled = debugOn
        if (debugOn && prefs.heldRulePackage.isNotEmpty()) {
            prefs.clearRuleHold()
            restoreDeadlineMs = 0L
        }
        return debugOn
    }

    /** Returns an adaptive poll delay balancing fast entry interception and low idle overhead. */
    @Synchronized
    fun nextPollDelayMs(): Long = when {
        cachedAnyDebugEnabled && (currentForeground == null || currentForeground !in prefs.safeLaunchPackages) ->
            FAST_POLL_INTERVAL_MS
        prefs.heldRulePackage.isNotEmpty() -> HOLDING_POLL_INTERVAL_MS
        else -> IDLE_POLL_INTERVAL_MS
    }

    /** Restores or clears held state when the watcher is turned off by the user. */
    @Synchronized
    fun releaseHoldOnStop() {
        restoreDeadlineMs = 0L
        if (prefs.heldRulePackage.isEmpty()) return
        if (prefs.autoRestoreOnExit) {
            restoreHeldState()
        } else {
            prefs.clearRuleHold()
        }
    }

    private fun isAnyDebugEnabled(state: DevState): Boolean =
        state.devOptionsEnabled || state.adbEnabled || (state.supportsWirelessAdb && state.wirelessAdbEnabled)

    companion object {
        const val FAST_POLL_INTERVAL_MS = 50L
        const val HOLDING_POLL_INTERVAL_MS = 250L
        const val IDLE_POLL_INTERVAL_MS = 500L
        const val POLL_INTERVAL_MS = FAST_POLL_INTERVAL_MS
        const val RESTORE_DELAY_MS = 8_000L
        const val SAFE_LAUNCH_GRACE_MS = 5_000L
        private const val INITIAL_LOOKBACK_MS = 10 * 60_000L
        private const val QUERY_OVERLAP_MS = 2_000L
        private const val USAGE_RECHECK_MS = 10_000L
        private const val TRANSIENT_STOP_GRACE_MS = 1_500L

        /** Transient system overlays/prompts that should not count as leaving a banking app. */
        val TRANSIENT_PACKAGES: Set<String> = setOf(
            "android",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.oplus.securitypermission",
            "com.coloros.securitypermission",
            "com.oplus.securepay",
            "com.coloros.securepay",
            "com.oplus.biometrics",
            "com.coloros.biometrics",
            "com.samsung.android.biometrics.app.setting",
            "com.samsung.android.samsungpass",
            "com.samsung.android.authfw",
            "com.lbe.security.miui",
            "com.miui.securitycenter",
            "com.miui.biometric",
            "com.vivo.permissionmanager",
            "com.iqoo.secure",
            "com.vivo.fingerprintui",
        )
    }
}
