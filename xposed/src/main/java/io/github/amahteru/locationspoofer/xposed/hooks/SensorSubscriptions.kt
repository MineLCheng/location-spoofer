package io.github.amahteru.locationspoofer.xposed.hooks

import java.util.IdentityHashMap

/** All operations are guarded by SensorStepHooker's lock. Listener equality is by identity. */
internal class SensorSubscriptions<T : Any> {
    private val registrations = IdentityHashMap<Any, MutableMap<Any, T>>()

    operator fun get(listener: Any, sensorKey: Any): T? = registrations[listener]?.get(sensorKey)

    fun add(listener: Any, sensorKey: Any, entry: T, validate: () -> Boolean = { true }): Boolean {
        if (this[listener, sensorKey] != null || !validate()) return false
        registrations.getOrPut(listener) { mutableMapOf() }[sensorKey] = entry
        return true
    }

    fun remove(listener: Any, sensorKey: Any?): Boolean {
        if (sensorKey == null) return registrations.remove(listener) != null
        val sensors = registrations[listener] ?: return false
        if (sensors.remove(sensorKey) == null) return false
        if (sensors.isEmpty()) registrations.remove(listener)
        return true
    }

    fun snapshot(): List<T> = registrations.values.flatMap { it.values }
    fun clear() = registrations.clear()
}

/** The cursor tracks what the handler actually consumed, never merely what was posted. */
internal data class StepCursor(
    val session: String,
    val epoch: Long,
    val count: Long,
    val timeMs: Long,
    val initial: Boolean = true,
) {
    /**
     * A late detector receives each crossing after it subscribed. A counter can coalesce
     * increments but must deliver its starting value first. Bound each handler turn, not
     * the total number of steps. Older segments may no longer be available after a rebase.
     */
    fun batch(
        counter: Boolean,
        target: Long,
        nowMs: Long,
        anchorCount: Long,
        anchorMs: Long,
        timeOfStep: (Long) -> Long,
    ): List<StepCursor> = buildList {
        if (counter && initial) add(copy(initial = false))
        if (target <= count) return@buildList
        val first = if (counter) target else count + 1
        val last = if (counter) target else minOf(target, count + 32)
        var previous = timeMs
        for (step in first..last) {
            val timestamp = if (step <= anchorCount) {
                // Interpolate only across the settled interval, never through the pause after it.
                val fraction = (step - count).toDouble() / (anchorCount - count)
                timeMs + ((anchorMs - timeMs).coerceAtLeast(0L) * fraction).toLong()
            } else {
                timeOfStep(step)
            }
            val latest = (nowMs - (target - step)).coerceAtLeast(previous + 1)
            previous = timestamp.coerceIn(previous + 1, latest)
            add(copy(count = step, timeMs = previous, initial = false))
        }
    }
}

/** At most one batch per registration can be awaiting execution on a Handler. */
internal class SensorDelivery(var cursor: StepCursor? = null) {
    private var pending: Any? = null
    private var moving = false

    fun suppressCallback(step: Boolean, synthetic: Boolean): Boolean =
        !synthetic && cursor != null && (step || moving)

    fun refresh(session: String?, epoch: Long, count: Long, nowMs: Long, moving: Boolean) {
        if (session == null) {
            cursor = null
            pending = null
        } else if (cursor?.session != session || cursor?.epoch != epoch) {
            cursor = StepCursor(session, epoch, count, nowMs)
            pending = null
        }
        // Preserve the last acknowledged value. A fresh batch can settle the final steps
        // up to a pause or arrival, without allowing old jobs to cross either transition.
        if (this.moving != moving) pending = null
        this.moving = moving
    }

    fun reserve(): Any? {
        if (pending != null || cursor == null) return null
        return Any().also { pending = it }
    }

    fun acknowledge(token: Any, step: StepCursor?): Boolean {
        if (token !== pending) return false
        if (step != null) cursor = step
        return true
    }

    fun complete(token: Any): Boolean {
        if (token !== pending) return false
        pending = null
        return true
    }

    fun invalidate() {
        pending = null
    }
}
