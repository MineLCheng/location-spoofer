package io.github.amahteru.locationspoofer.xposed.hooks

import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.StepEngine
import io.github.amahteru.locationspoofer.utils.StepSnapshot

/**
 * Hold only speculative crossings briefly so a pause arriving over Binder can cancel them.
 * A publisher checkpoint is authoritative immediately. Neither the sensor timestamp nor
 * the subscription baseline is shifted. Both sensor types use this same delivery horizon.
 */
internal class StepWindow(
    private val config: SpoofConfig,
    private val frame: StepSnapshot,
) {
    private val anchor = requireNotNull(config.stepAnchor)
    private val cutoff = maxOf(anchor.elapsedMs, frame.nowMs - SETTLE_MS)
    val count: Long = StepEngine.countAt(config, cutoff).coerceAtMost(frame.count)

    /** A registration can itself land between a pause and the arrival of its checkpoint. */
    fun readyCursor(cursor: StepCursor): StepCursor? {
        if (!cursor.initial) return cursor
        // Recheck the registration boundary before acknowledging the first reading.
        // Never include a step taken after registration, even after the cache wraps.
        val baseline = minOf(cursor.count, StepEngine.countAt(config, cursor.timeMs))
        if (cursor.timeMs > cutoff && baseline > count) return null
        return if (baseline == cursor.count) cursor else cursor.copy(count = baseline)
    }

    val nextDelayMs: Long
        get() {
            // The last crossing might still be waiting when a joystick expires or a route ends.
            if (!frame.moving && count == frame.count) {
                // A fluctuating near-threshold route can resume without another publication.
                return if (frame.speedMs > 0.0) SETTLE_MS else Long.MAX_VALUE
            }
            val next = StepEngine.timeOfStep(config, count + 1, frame.nowMs + 1_000L)
            return (next + SETTLE_MS - frame.nowMs).coerceIn(1L, 1_000L)
        }

    fun batch(cursor: StepCursor, counter: Boolean): List<StepCursor> =
        cursor.batch(counter, count, frame.nowMs) { step ->
            val crossing = StepEngine.timeOfStep(config, step, frame.nowMs)
            // A very long stall can outlive the timestamp cache. Keep every pulse, packed
            // at the oldest known footfall in nanosecond order, never across a pause.
            if (crossing > 0) crossing
            else anchor.recentStepTimesMs.firstOrNull() ?: anchor.lastStepMs
        }

    companion object {
        internal const val SETTLE_MS = 200L
    }
}
