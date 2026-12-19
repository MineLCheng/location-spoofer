package io.github.amahteru.locationspoofer.xposed.utils

import android.content.SharedPreferences
import io.github.amahteru.locationspoofer.utils.FrameworkConfigChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class FrameworkConfigReceiver(
    private val getPreferences: () -> SharedPreferences,
    private val readFile: (String) -> String,
    private val onConfig: (FrameworkConfigSnapshot) -> Unit,
    private val onError: (Exception) -> Unit,
    private val readHead: () -> String? = { null },
) : AutoCloseable {
    private val executor = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "LocationSpoofer-ConfigReceiver").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var preferences: SharedPreferences? = null
    private var lastSnapshot: String? = null
    private var lastHead: String? = null
    private var applied: FrameworkConfigSnapshot? = null
    private var lastErrorAt = 0L
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == FrameworkConfigChannel.SNAPSHOT_KEY) {
            if (!closed) runCatching { executor.execute { refresh() } }
        }
    }

    fun start() {
        refresh()
        executor.scheduleWithFixedDelay({ refresh() }, 2, 2, TimeUnit.SECONDS)
    }

    @Synchronized
    internal fun refresh() {
        if (closed) return
        // Pick one winner before making either transport visible. In particular a
        // stale preferences snapshot must not briefly restart a stopped session on reload.
        var winner = applied
        var prefsText = lastSnapshot
        var headText = lastHead
        try {
            val prefs =
                preferences
                    ?: getPreferences().also {
                        it.registerOnSharedPreferenceChangeListener(listener)
                        preferences = it
                    }
            val text = prefs.getString(FrameworkConfigChannel.SNAPSHOT_KEY, null)
            if (text != null && text != lastSnapshot) {
                val candidate = FrameworkConfigSnapshot.decode(text, readFile)
                if (candidate.supersedes(winner, requireNewer = false)) winner = candidate
                prefsText = text
            }
        } catch (error: Exception) {
            preferences?.let {
                runCatching { it.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            preferences = null
            report(error)
        }
        try {
            val head = readHead()
            if (head != null && head != lastHead) {
                val candidate = FrameworkConfigSnapshot.decode(head, readFile).copy(source = HEAD_SOURCE)
                if (candidate.supersedes(winner, requireNewer = true)) winner = candidate
                headText = head
            }
        } catch (error: Exception) {
            report(error)
        }
        try {
            if (winner != null && winner !== applied) onConfig(winner)
            applied = winner
            lastSnapshot = prefsText
            lastHead = headText
        } catch (error: Exception) {
            // Do not mark either source read if the consumer could not apply it.
            report(error)
        }
    }

    private fun report(error: Exception) {
        val now = System.currentTimeMillis()
        if (now - lastErrorAt >= 60_000) {
            lastErrorAt = now
            runCatching { onError(error) }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        executor.shutdownNow()
        preferences?.let { runCatching { it.unregisterOnSharedPreferenceChangeListener(listener) } }
        preferences = null
    }

    companion object {
        const val HEAD_SOURCE = "libxposed:head-file"
    }
}
