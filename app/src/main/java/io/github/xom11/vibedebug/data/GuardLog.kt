package io.github.xom11.vibedebug.data

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.core.content.edit
import io.github.xom11.vibedebug.R
import io.github.xom11.vibedebug.model.DevState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class GuardEvent(@param:StringRes val label: Int) {
    START(R.string.guard_start),
    STOP(R.string.guard_stop),
    START_FAILED(R.string.guard_start_failed),
    POLL_FAILED(R.string.guard_poll_failed),
    NO_WRITE(R.string.guard_no_write),
    NO_USAGE(R.string.guard_no_usage),
    POLICY(R.string.guard_policy),
    ACCESS_OK(R.string.guard_access_ok),
    DISABLED(R.string.guard_disabled),
    DISABLE_FAILED(R.string.guard_disable_failed),
    RESTORE_PENDING(R.string.guard_restore_pending),
    RESTORE_CANCELLED(R.string.guard_restore_cancelled),
    RESTORED(R.string.guard_restored),
    RESTORE_FAILED(R.string.guard_restore_failed),
    HOLD_CLEARED(R.string.guard_hold_cleared),
}

internal data class DebugFlags(val dev: Boolean, val usb: Boolean, val wifi: Boolean) {
    constructor(state: DevState) : this(state.devOptionsEnabled, state.adbEnabled, state.wirelessAdbEnabled)

    fun encode() = listOf(dev, usb, wifi).joinToString("/") { if (it) "1" else "0" }
}

/** Only fixed event codes, wall-clock times and debug switches, never usage events or exception text. */
internal class GuardLog(context: Context) {
    private val prefs = context.getSharedPreferences("app_guard_log", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) = synchronized(lock) { prefs.edit { putBoolean("enabled", value) } }

    private fun lines() = prefs.getString("events", null).orEmpty().lineSequence().filter { it.isNotEmpty() }

    fun record(event: GuardEvent, before: DebugFlags? = null, after: DebugFlags? = null) {
        synchronized(lock) {
            if (!enabled) return
            val flags = listOfNotNull(before, after).joinToString(" -> ") { it.encode() }
            val payload = "${event.name} $flags"
            val recent = lines().take(LIMIT - 1).toList()
            if (event in repeatedChecks && recent.firstOrNull()?.substringAfter(' ') == payload) return
            val entry = "${System.currentTimeMillis()} $payload"
            prefs.edit { putString("events", (listOf(entry) + recent).joinToString("\n")) }
        }
    }

    fun entries(context: Context): List<String> {
        val format = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss.SSS", Locale.ROOT)
            .withZone(ZoneId.systemDefault())
        return lines().mapNotNull { line ->
            val time = line.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
            val payload = line.substringAfter(' ')
            val event = GuardEvent.entries.find { it.name == payload.substringBefore(' ') }
                ?: return@mapNotNull null
            val flags = payload.substringAfter(' ', "")
            val title = "${format.format(Instant.ofEpochMilli(time))}  ${context.getString(event.label)}"
            if (flags.isEmpty()) title else "$title\n$flags"
        }.toList()
    }

    fun observe(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun clear() = synchronized(lock) { prefs.edit { remove("events") } }

    companion object {
        const val LIMIT = 100
        private val lock = Any()
        private val repeatedChecks = setOf(
            GuardEvent.START_FAILED, GuardEvent.POLL_FAILED, GuardEvent.POLICY,
            GuardEvent.NO_USAGE, GuardEvent.NO_WRITE,
        )
    }
}
