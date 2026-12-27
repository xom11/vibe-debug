package io.github.xom11.vibedebug.rules

import android.content.Context
import android.os.PowerManager

/** Minimal handle wrapping an Android [PowerManager.WakeLock] for testability. */
interface DimWakeLockHandle {
    val isHeld: Boolean
    fun acquire(timeoutMs: Long)
    fun release()
}

/**
 * [DimWakeLockHandle] backed by [PowerManager.SCREEN_DIM_WAKE_LOCK] so the screen stays bright
 * during active input, dims to minimum brightness without locking after the user's normal
 * screen timeout (matching USB stay-awake), and turns off immediately on release or expiry.
 */
class AndroidDimWakeLockHandle(context: Context) : DimWakeLockHandle {
    private val appContext = context.applicationContext ?: context

    @Suppress("DEPRECATION")
    private val wakeLock: PowerManager.WakeLock? by lazy {
        appContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.apply { setReferenceCounted(false) }
    }

    override val isHeld: Boolean
        get() = runCatching { wakeLock?.isHeld == true }.getOrDefault(false)

    override fun acquire(timeoutMs: Long) {
        if (timeoutMs <= 0L) return
        runCatching {
            wakeLock?.acquire(timeoutMs)
        }
    }

    override fun release() {
        runCatching {
            val lock = wakeLock ?: return
            if (lock.isHeld) {
                lock.release()
            }
        }
    }

    private companion object {
        const val WAKE_LOCK_TAG = "VibeDebug:WirelessKeepAwake"
    }
}

/**
 * Manages the bounded [PowerManager.SCREEN_DIM_WAKE_LOCK] lifecycle for Wireless Debugging.
 *
 * Unlike mutating `Settings.System.SCREEN_OFF_TIMEOUT`, holding a dim wake lock:
 * - preserves the user's normal screen timeout so the display dims to minimum brightness while
 *   staying unlocked during idle pauses (matching USB debugging's Stay Awake behavior),
 * - automatically releases if the app dies, Wireless Debugging turns off, the screen turns off,
 *   or no session activity occurs within the bounded idle window, letting the screen sleep.
 */
class WirelessKeepAwakeController(
    private val wakeLock: DimWakeLockHandle,
) {
    private var holding: Boolean = false
    private var idleExpired: Boolean = false
    private var lastActivityMs: Long = 0L
    private var holdDeadlineMs: Long = 0L

    @Synchronized
    fun isHolding(): Boolean = holding && wakeLock.isHeld

    /**
     * Reconciles wake lock state with current feature arming, wireless ADB state, and screen state.
     * Returns `true` if the dim wake lock is currently active.
     */
    @Synchronized
    fun sync(
        armed: Boolean,
        wirelessAdbEnabled: Boolean,
        screenInteractive: Boolean,
        screenOffTimeoutMs: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!armed || !wirelessAdbEnabled || !screenInteractive) {
            releaseInternal(resetIdleExpired = true)
            return false
        }
        if (idleExpired) {
            if (holding) releaseInternal(resetIdleExpired = false)
            return false
        }
        if (!holding || !wakeLock.isHeld) {
            val timeoutMs = computeIdleTimeoutMs(screenOffTimeoutMs)
            lastActivityMs = maxOf(lastActivityMs, nowMs)
            holdDeadlineMs = nowMs + timeoutMs
            wakeLock.acquire(timeoutMs)
            holding = wakeLock.isHeld
            return holding
        }
        if (nowMs >= holdDeadlineMs) {
            releaseInternal(resetIdleExpired = false)
            idleExpired = true
            return false
        }
        return true
    }

    /** Refreshes the idle deadline when fresh user or ADB session activity is observed. */
    @Synchronized
    fun onActivity(
        armed: Boolean,
        wirelessAdbEnabled: Boolean,
        screenInteractive: Boolean,
        screenOffTimeoutMs: Int,
        activityAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!armed || !wirelessAdbEnabled || !screenInteractive) return false
        if (activityAtMs <= 0L || activityAtMs <= lastActivityMs) return isHolding()
        // Ignore obviously future timestamps from clock jumps.
        val clampedActivityMs = minOf(activityAtMs, nowMs)
        if (clampedActivityMs <= lastActivityMs) return isHolding()

        lastActivityMs = clampedActivityMs
        idleExpired = false
        val timeoutMs = computeIdleTimeoutMs(screenOffTimeoutMs)
        val newDeadline = nowMs + timeoutMs
        if (!holding || !wakeLock.isHeld || newDeadline - holdDeadlineMs >= REFRESH_DEBOUNCE_MS) {
            holdDeadlineMs = newDeadline
            wakeLock.acquire(timeoutMs)
            holding = wakeLock.isHeld
        }
        return holding
    }

    /** Releases the wake lock immediately when the screen turns off so sleep stays unobstructed. */
    @Synchronized
    fun onScreenOff() {
        releaseInternal(resetIdleExpired = true)
    }

    /** Starts a fresh bounded hold when the screen wakes while wireless debugging is active. */
    @Synchronized
    fun onScreenOn(
        armed: Boolean,
        wirelessAdbEnabled: Boolean,
        screenOffTimeoutMs: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        idleExpired = false
        return sync(
            armed = armed,
            wirelessAdbEnabled = wirelessAdbEnabled,
            screenInteractive = true,
            screenOffTimeoutMs = screenOffTimeoutMs,
            nowMs = nowMs,
        )
    }

    /** Called when the scheduled idle timer fires; releases the hold if the deadline was reached. */
    @Synchronized
    fun onIdleTimeoutCheck(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!holding) return false
        if (nowMs >= holdDeadlineMs) {
            releaseInternal(resetIdleExpired = false)
            idleExpired = true
            return false
        }
        return wakeLock.isHeld
    }

    /** Returns remaining milliseconds until the current idle deadline, or `null` if not holding. */
    @Synchronized
    fun remainingTimeoutMs(nowMs: Long = System.currentTimeMillis()): Long? {
        if (!holding || holdDeadlineMs <= 0L) return null
        return (holdDeadlineMs - nowMs).coerceAtLeast(1L)
    }

    /** Releases any held wake lock and clears controller state. */
    @Synchronized
    fun release() {
        releaseInternal(resetIdleExpired = true)
        lastActivityMs = 0L
    }

    private fun releaseInternal(resetIdleExpired: Boolean) {
        wakeLock.release()
        holding = false
        holdDeadlineMs = 0L
        if (resetIdleExpired) {
            idleExpired = false
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60_000L
        const val MIN_DIM_HOLD_MS = 3 * 60_000L
        const val MAX_IDLE_TIMEOUT_MS = 15 * 60_000L
        const val REFRESH_DEBOUNCE_MS = 30_000L
        private const val DEFAULT_SCREEN_TIMEOUT_MS = 60_000L
        private const val MAX_SANE_SCREEN_TIMEOUT_MS = 30 * 60_000

        /**
         * Computes a bounded idle timeout that gives at least [MIN_DIM_HOLD_MS] of dimmed-unlocked
         * grace past the user's normal [screenOffTimeoutMs] before automatically releasing so the
         * screen turns off once a Wi-Fi debugging session ends.
         */
        fun computeIdleTimeoutMs(screenOffTimeoutMs: Int): Long {
            val effectiveScreenTimeout = if (screenOffTimeoutMs in 1 until MAX_SANE_SCREEN_TIMEOUT_MS) {
                screenOffTimeoutMs.toLong()
            } else {
                DEFAULT_SCREEN_TIMEOUT_MS
            }
            return maxOf(DEFAULT_IDLE_TIMEOUT_MS, effectiveScreenTimeout + MIN_DIM_HOLD_MS)
                .coerceAtMost(MAX_IDLE_TIMEOUT_MS)
        }
    }
}
