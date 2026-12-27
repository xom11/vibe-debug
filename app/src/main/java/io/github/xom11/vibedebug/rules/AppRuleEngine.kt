package io.github.xom11.vibedebug.rules

import android.Manifest
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import io.github.xom11.vibedebug.data.AppPreferences
import io.github.xom11.vibedebug.data.AppRuleMode
import io.github.xom11.vibedebug.data.AutoOffManager
import io.github.xom11.vibedebug.data.DebugFlags
import io.github.xom11.vibedebug.data.DevSettingsController
import io.github.xom11.vibedebug.data.GuardEvent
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
    val latestPausedPackage: String? = null,
    val latestPausedAtMs: Long = 0L,
    val latestEarlyTriggerPackage: String? = null,
    val latestEarlyTriggerAtMs: Long = 0L,
    val latestBucketActivePackage: String? = null,
    val latestBucketActiveAtMs: Long = 0L,
    val transientResumedAtMs: Long = 0L,
    val latestActivityAtMs: Long = 0L,
    val maxEventTs: Long = 0L,
)

/** Queries device Usage Access state and foreground app transitions. */
interface ForegroundAppDetector {
    fun hasUsageAccess(): Boolean
    fun isScreenInteractive(): Boolean
    fun isKeyguardLocked(): Boolean = false
    fun getDefaultLauncherPackage(): String? = null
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

    override fun isKeyguardLocked(): Boolean =
        appContext.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun getDefaultLauncherPackage(): String? {
        val pm = appContext.packageManager ?: return null
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrNull()
        return resolveInfo?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" }
    }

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
        // AOSP UsageStatsService filters strictly with event.mTimeStamp < endTime.
        val queryToMs = if (toMs <= Long.MAX_VALUE - QUERY_END_SLOP_MS) toMs + QUERY_END_SLOP_MS else toMs
        val events = queryLifecycleUsageEvents(usm, fromMs, queryToMs) ?: return ForegroundEventsSnapshot()

        val event = UsageEvents.Event()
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
        var latestActivityAtMs = 0L
        var maxEventTs = 0L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val eventType = event.eventType
            val isTrackedEvent = eventType == resumedEventType ||
                eventType == pausedEventType ||
                (hasStoppedType && eventType == UsageEvents.Event.ACTIVITY_STOPPED) ||
                eventType == UsageEvents.Event.USER_INTERACTION ||
                eventType == UsageEvents.Event.SHORTCUT_INVOCATION ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    eventType == UsageEvents.Event.STANDBY_BUCKET_CHANGED)
            if (!isTrackedEvent) continue

            val ts = event.timeStamp
            if (ts > maxEventTs) {
                maxEventTs = ts
            }

            val pkg = event.packageName
            if (pkg.isNullOrBlank()) continue

            if (
                eventType == resumedEventType ||
                eventType == pausedEventType ||
                (hasStoppedType && eventType == UsageEvents.Event.ACTIVITY_STOPPED) ||
                eventType == UsageEvents.Event.USER_INTERACTION
            ) {
                if (ts > latestActivityAtMs) {
                    latestActivityAtMs = ts
                }
            }

            when {
                eventType == resumedEventType -> {
                    if (pkg in transientPackages) {
                        if (ts > transientResumedAtMs) {
                            transientResumedAtMs = ts
                        }
                    } else if (ts >= latestResumedAtMs) {
                        latestResumedPackage = pkg
                        latestResumedClassName = event.className?.takeIf { it.isNotBlank() }
                        latestResumedAtMs = ts
                    }
                }
                eventType == pausedEventType -> {
                    if (pkg !in transientPackages && ts >= latestPausedAtMs) {
                        latestPausedPackage = pkg
                        latestPausedAtMs = ts
                    }
                }
                hasStoppedType && eventType == UsageEvents.Event.ACTIVITY_STOPPED -> {
                    if (pkg !in transientPackages && ts >= latestStoppedAtMs) {
                        latestStoppedPackage = pkg
                        latestStoppedClassName = event.className?.takeIf { it.isNotBlank() }
                        latestStoppedAtMs = ts
                    }
                }
                eventType == UsageEvents.Event.SHORTCUT_INVOCATION -> {
                    if (pkg !in transientPackages && ts >= latestEarlyTriggerAtMs) {
                        latestEarlyTriggerPackage = pkg
                        latestEarlyTriggerAtMs = ts
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    eventType == UsageEvents.Event.STANDBY_BUCKET_CHANGED -> {
                    if (
                        pkg !in transientPackages &&
                        event.appStandbyBucket == UsageStatsManager.STANDBY_BUCKET_ACTIVE &&
                        ts >= latestBucketActiveAtMs
                    ) {
                        latestBucketActivePackage = pkg
                        latestBucketActiveAtMs = ts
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
            latestActivityAtMs = latestActivityAtMs,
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
                        UsageEvents.Event.USER_INTERACTION,
                        UsageEvents.Event.SHORTCUT_INVOCATION,
                        UsageEvents.Event.STANDBY_BUCKET_CHANGED,
                    )
                    .build()
                usm.queryEvents(query)
            }.getOrNull() ?: runCatching { usm.queryEvents(fromMs, toMs) }.getOrNull()
        } else {
            runCatching { usm.queryEvents(fromMs, toMs) }.getOrNull()
        }
    }

    private companion object {
        private const val QUERY_END_SLOP_MS = 1_000L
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
    private val isUsbAdbOverAc: () -> Boolean = { false },
    private val onSurfaceSync: () -> Unit = {},
    private val onActivityDetected: (Long) -> Unit = {},
) {

    private var currentForeground: String? = null
    private var currentForegroundClass: String? = null
    private var lastEventTs: Long = 0L
    private var lastHandledResumedTs: Long = 0L
    private var lastTransientResumedTs: Long = 0L
    private var lastPollNowMs: Long = 0L
    private var lastClearedStopTs: Long = 0L
    private var lastHandledEarlyTriggerTs: Long = 0L
    private var lastSeenBucketActiveTs: Long = 0L
    private var lastPausedPackage: String? = null
    private var lastPausedAtMs: Long = 0L
    private var pendingBucketTriggerPackage: String? = null
    private var pendingBucketTriggerTs: Long = 0L
    private var transitionBurstUntilMs: Long = 0L
    private var restoreDeadlineMs: Long = 0L
    private var suppressRestoreUntilMs: Long = 0L
    private var cachedUsageAccess: Boolean = false
    private var cachedHasWritePermission: Boolean = false
    private var cachedBlockedByPolicy: Boolean = false
    private var cachedAnyDebugEnabled: Boolean = true
    private var cachedDefaultLauncherPackage: String? = null
    private var usageCheckedAtMs: Long? = null
    private var lastAccess: GuardEvent? = null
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

        if (
            lastEventTs > nowMs ||
            lastHandledResumedTs > nowMs ||
            lastTransientResumedTs > nowMs ||
            lastPollNowMs > nowMs ||
            lastClearedStopTs > nowMs ||
            lastHandledEarlyTriggerTs > nowMs ||
            lastSeenBucketActiveTs > nowMs ||
            lastPausedAtMs > nowMs
        ) {
            lastEventTs = 0L
            lastHandledResumedTs = 0L
            lastTransientResumedTs = 0L
            lastPollNowMs = 0L
            lastClearedStopTs = 0L
            lastHandledEarlyTriggerTs = 0L
            lastSeenBucketActiveTs = 0L
            lastPausedPackage = null
            lastPausedAtMs = 0L
            pendingBucketTriggerPackage = null
            pendingBucketTriggerTs = 0L
            transitionBurstUntilMs = 0L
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
            cachedDefaultLauncherPackage = detector.getDefaultLauncherPackage()
            usageCheckedAtMs = nowMs
            val access = when {
                cachedBlockedByPolicy -> GuardEvent.POLICY
                !cachedHasWritePermission -> GuardEvent.NO_WRITE
                !cachedUsageAccess -> GuardEvent.NO_USAGE
                else -> GuardEvent.ACCESS_OK
            }
            if (access != lastAccess) {
                prefs.guardLog.record(access, DebugFlags(state))
                lastAccess = access
            }
        }
        if (!cachedHasWritePermission || cachedBlockedByPolicy || !cachedUsageAccess) return false

        val minLookback = (nowMs - INITIAL_LOOKBACK_MS).coerceAtLeast(0L)
        val fromMs = if (lastPollNowMs == 0L) {
            minLookback
        } else {
            val anchorMs = maxOf(lastEventTs, lastPollNowMs)
            (anchorMs - QUERY_OVERLAP_MS).coerceAtLeast(minLookback)
        }
        val snapshot = detector.queryForegroundEvents(
            fromMs = fromMs,
            toMs = nowMs,
            transientPackages = TRANSIENT_PACKAGES
        )
        lastPollNowMs = nowMs
        if (snapshot.maxEventTs > lastEventTs) {
            lastEventTs = snapshot.maxEventTs
        }
        if (snapshot.latestActivityAtMs > 0L) {
            onActivityDetected(snapshot.latestActivityAtMs)
        }
        if (snapshot.transientResumedAtMs > lastTransientResumedTs) {
            lastTransientResumedTs = snapshot.transientResumedAtMs
        }
        if (snapshot.latestPausedPackage != null && snapshot.latestPausedAtMs > lastPausedAtMs) {
            lastPausedPackage = snapshot.latestPausedPackage
            lastPausedAtMs = snapshot.latestPausedAtMs
            if (cachedAnyDebugEnabled) {
                transitionBurstUntilMs = maxOf(transitionBurstUntilMs, nowMs + TRANSITION_BURST_MS)
            }
        }

        val keyguardLocked = detector.isKeyguardLocked()
        val isStopCoveredByTransient: (Long) -> Boolean = { stopTs ->
            val recentMem = lastTransientResumedTs >= lastHandledResumedTs &&
                abs(lastTransientResumedTs - stopTs) <= TRANSIENT_STOP_GRACE_MS
            val recentSnap = snapshot.transientResumedAtMs > 0L &&
                abs(snapshot.transientResumedAtMs - stopTs) <= TRANSIENT_STOP_GRACE_MS
            recentMem || recentSnap
        }

        val previousFg = currentForeground
        val resumedStoppedInSnapshot = !keyguardLocked &&
            snapshot.latestResumedPackage != null &&
            snapshot.latestStoppedPackage == snapshot.latestResumedPackage &&
            snapshot.latestStoppedAtMs > snapshot.latestResumedAtMs &&
            (snapshot.latestResumedClassName == null ||
                snapshot.latestStoppedClassName == null ||
                snapshot.latestStoppedClassName == snapshot.latestResumedClassName) &&
            !isStopCoveredByTransient(snapshot.latestStoppedAtMs)

        val resumeNotSupersededByStop = snapshot.latestResumedAtMs > lastClearedStopTs ||
            (snapshot.latestResumedAtMs == lastClearedStopTs &&
                snapshot.latestResumedPackage != snapshot.latestStoppedPackage)

        val isNewResume = snapshot.latestResumedPackage != null &&
            !resumedStoppedInSnapshot &&
            resumeNotSupersededByStop &&
            (snapshot.latestResumedAtMs > lastHandledResumedTs || snapshot.latestResumedPackage != previousFg)

        if (isNewResume) {
            currentForeground = snapshot.latestResumedPackage
            currentForegroundClass = snapshot.latestResumedClassName
            if (snapshot.latestResumedAtMs > lastHandledResumedTs) {
                lastHandledResumedTs = snapshot.latestResumedAtMs
            }
        } else if (
            !keyguardLocked &&
            currentForeground != null &&
            snapshot.latestStoppedPackage == currentForeground &&
            snapshot.latestStoppedAtMs > lastHandledResumedTs
        ) {
            val matchesCurrentActivity = currentForegroundClass == null ||
                snapshot.latestStoppedClassName == currentForegroundClass
            if (matchesCurrentActivity && !isStopCoveredByTransient(snapshot.latestStoppedAtMs)) {
                currentForeground = null
                currentForegroundClass = null
                if (snapshot.latestStoppedAtMs > lastClearedStopTs) {
                    lastClearedStopTs = snapshot.latestStoppedAtMs
                }
            }
        }

        val fg = currentForeground
        val listedPackages = prefs.safeLaunchPackages.toSet()
        val inListedApp = fg != null && fg in listedPackages

        var earlyTriggeredPkg: String? = null
        val shortcutPkg = snapshot.latestEarlyTriggerPackage
        if (
            shortcutPkg != null &&
            shortcutPkg in listedPackages &&
            snapshot.latestEarlyTriggerAtMs > lastHandledEarlyTriggerTs &&
            nowMs - snapshot.latestEarlyTriggerAtMs <= EARLY_TRIGGER_MAX_AGE_MS
        ) {
            earlyTriggeredPkg = shortcutPkg
            lastHandledEarlyTriggerTs = snapshot.latestEarlyTriggerAtMs
        }

        val bucketPkg = snapshot.latestBucketActivePackage
        if (
            bucketPkg != null &&
            bucketPkg in listedPackages &&
            snapshot.latestBucketActiveAtMs > lastHandledEarlyTriggerTs &&
            snapshot.latestBucketActiveAtMs > lastSeenBucketActiveTs &&
            nowMs - snapshot.latestBucketActiveAtMs <= EARLY_TRIGGER_MAX_AGE_MS
        ) {
            lastSeenBucketActiveTs = snapshot.latestBucketActiveAtMs
            pendingBucketTriggerPackage = bucketPkg
            pendingBucketTriggerTs = snapshot.latestBucketActiveAtMs
            if (cachedAnyDebugEnabled) {
                transitionBurstUntilMs = maxOf(transitionBurstUntilMs, nowMs + TRANSITION_BURST_MS)
            }
        }

        val pendingBucketPkg = pendingBucketTriggerPackage
        if (pendingBucketPkg != null) {
            if (
                pendingBucketPkg !in listedPackages ||
                abs(nowMs - pendingBucketTriggerTs) > EARLY_TRIGGER_PAUSE_CORRELATION_MS * 2
            ) {
                pendingBucketTriggerPackage = null
                pendingBucketTriggerTs = 0L
            } else if (
                lastPausedAtMs > 0L &&
                lastPausedPackage != pendingBucketPkg &&
                abs(pendingBucketTriggerTs - lastPausedAtMs) <= EARLY_TRIGGER_PAUSE_CORRELATION_MS
            ) {
                if (earlyTriggeredPkg == null) {
                    earlyTriggeredPkg = pendingBucketPkg
                }
                if (pendingBucketTriggerTs > lastHandledEarlyTriggerTs) {
                    lastHandledEarlyTriggerTs = pendingBucketTriggerTs
                }
                pendingBucketTriggerPackage = null
                pendingBucketTriggerTs = 0L
            }
        }

        val wasPending = restoreDeadlineMs != 0L
        if (inListedApp && isNewResume) {
            restoreDeadlineMs = 0L
            applyRuleForPackage(
                pkg = fg,
                mode = AppRuleMode.DEV_OFF,
                recordHold = true,
            )
        } else if (earlyTriggeredPkg != null) {
            restoreDeadlineMs = 0L
            suppressRestoreUntilMs = maxOf(suppressRestoreUntilMs, nowMs + EARLY_TRIGGER_GRACE_MS)
            applyRuleForPackage(
                pkg = earlyTriggeredPkg,
                mode = AppRuleMode.DEV_OFF,
                recordHold = true,
            )
        }

        val hasHold = prefs.heldRulePackage.isNotEmpty()
        when {
            inListedApp -> restoreDeadlineMs = 0L
            !hasHold -> restoreDeadlineMs = 0L
            !prefs.autoRestoreOnExit -> restoreDeadlineMs = 0L // Keep hold saved for manual 1-tap Restore in notification
            keyguardLocked -> restoreDeadlineMs = 0L
            nowMs < suppressRestoreUntilMs -> Unit
            restoreDeadlineMs == 0L -> {
                restoreDeadlineMs = nowMs + RESTORE_DELAY_MS
                prefs.guardLog.record(GuardEvent.RESTORE_PENDING)
            }
            nowMs >= restoreDeadlineMs -> {
                restoreDeadlineMs = 0L
                restoreHeldState()
                return true
            }
        }
        if (wasPending && restoreDeadlineMs == 0L) prefs.guardLog.record(GuardEvent.RESTORE_CANCELLED)
        return true
    }

    /** Turns off debugging according to [mode] and optionally persists pre-rule flags for restore. */
    @Synchronized
    fun applyRuleForPackage(
        pkg: String,
        mode: AppRuleMode,
        recordHold: Boolean
    ): Boolean {
        val turnOffDevOptions = mode == AppRuleMode.DEV_OFF
        isMutatingSettings = true
        return try {
            val result = controller.disableDebuggingForRule(turnOffDevOptions) ?: run {
                prefs.guardLog.record(GuardEvent.DISABLE_FAILED)
                return false
            }
            val hadTargetOn = if (turnOffDevOptions) {
                result.prevDev || result.prevUsb || result.prevWifi
            } else {
                result.prevUsb || result.prevWifi
            }
            if (!hadTargetOn) {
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
                cachedAnyDebugEnabled = result.anyDebugRemaining
                return false
            }

            val dev = if (turnOffDevOptions) prefs.heldDevOptions || result.prevDev else prefs.heldDevOptions
            val usb = prefs.heldUsbDebug || result.prevUsb
            val wifi = prefs.heldWirelessDebug || result.prevWifi
            if (recordHold) {
                if (dev || usb || wifi) {
                    prefs.saveRuleHold(pkg, dev = dev, usb = usb, wifi = wifi)
                }
            } else {
                prefs.clearRuleHold()
            }

            cachedAnyDebugEnabled = result.anyDebugRemaining
            val failed = result.remainingUsb || result.remainingWifi || (turnOffDevOptions && result.remainingDev)
            prefs.guardLog.record(
                if (failed) GuardEvent.DISABLE_FAILED else GuardEvent.DISABLED,
                DebugFlags(result.prevDev, result.prevUsb, result.prevWifi),
                DebugFlags(result.remainingDev, result.remainingUsb, result.remainingWifi),
            )
            if (result.changed) {
                syncKeepAwakeWithMode()
                if (!result.remainingUsb) {
                    autoOffManager?.cancel()
                }
                onSurfaceSync()
            }
            result.changed
        } finally {
            isMutatingSettings = false
        }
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
        if (state.blockedByPolicy || !controller.hasWritePermission()) {
            prefs.guardLog.record(if (state.blockedByPolicy) GuardEvent.POLICY else GuardEvent.NO_WRITE)
            prefs.guardLog.record(GuardEvent.RESTORE_FAILED, DebugFlags(state))
            return false
        }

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
            val restored = (!dev || updated.devOptionsEnabled) && (!usb || updated.adbEnabled) &&
                (!wifi || updated.wirelessAdbEnabled)
            prefs.guardLog.record(
                if (restored) GuardEvent.RESTORED else GuardEvent.RESTORE_FAILED,
                DebugFlags(state),
                DebugFlags(updated),
            )
            if (changed) {
                syncKeepAwakeWithMode()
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
        if (restoreDeadlineMs != 0L) prefs.guardLog.record(GuardEvent.RESTORE_CANCELLED)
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
        syncKeepAwakeWithMode()
        if (debugOn && prefs.heldRulePackage.isNotEmpty()) {
            prefs.clearRuleHold()
            restoreDeadlineMs = 0L
            prefs.guardLog.record(GuardEvent.HOLD_CLEARED, DebugFlags(state))
        }
        return debugOn
    }

    /** Returns an adaptive poll delay balancing fast entry interception and low idle overhead. */
    @Synchronized
    fun nextPollDelayMs(nowMs: Long = System.currentTimeMillis()): Long = when {
        cachedAnyDebugEnabled && nowMs < transitionBurstUntilMs -> BURST_POLL_INTERVAL_MS
        cachedAnyDebugEnabled && cachedDefaultLauncherPackage != null &&
            currentForeground == cachedDefaultLauncherPackage -> LAUNCHER_POLL_INTERVAL_MS
        cachedAnyDebugEnabled -> FAST_POLL_INTERVAL_MS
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

    private fun syncKeepAwakeWithMode() {
        controller.syncKeepAwakeWithUsb(
            keepAwakeOnUsb = prefs.keepAwakeOnUsb,
            mode = prefs.keepAwakeMode,
            usbAdbOverAc = isUsbAdbOverAc(),
        )
    }

    private fun isAnyDebugEnabled(state: DevState): Boolean =
        state.devOptionsEnabled || state.adbEnabled || (state.supportsWirelessAdb && state.wirelessAdbEnabled)

    companion object {
        const val BURST_POLL_INTERVAL_MS = 10L
        const val LAUNCHER_POLL_INTERVAL_MS = 20L
        const val FAST_POLL_INTERVAL_MS = 50L
        const val HOLDING_POLL_INTERVAL_MS = 250L
        const val IDLE_POLL_INTERVAL_MS = 500L
        const val POLL_INTERVAL_MS = FAST_POLL_INTERVAL_MS
        const val RESTORE_DELAY_MS = 8_000L
        const val SAFE_LAUNCH_GRACE_MS = 5_000L
        const val TRANSITION_BURST_MS = 500L
        const val EARLY_TRIGGER_PAUSE_CORRELATION_MS = 300L
        const val EARLY_TRIGGER_GRACE_MS = 3_000L
        const val EARLY_TRIGGER_MAX_AGE_MS = 2_000L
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
            "com.android.nfc",
            "com.android.credentialmanager",
            "com.oplus.securitypermission",
            "com.coloros.securitypermission",
            "com.oplus.securepay",
            "com.coloros.securepay",
            "com.oplus.biometrics",
            "com.coloros.biometrics",
            "com.oplus.safecenter",
            "com.oplus.securitykeyboard",
            "com.oplus.pay",
            "com.oneplus.faceunlock",
            "com.oplus.exserviceui",
            "com.coloros.smartsidebar",
            "com.coloros.floatassistant",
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
