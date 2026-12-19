package io.github.amahteru.locationspoofer.utils

import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.model.StepAnchor
import java.util.UUID
import kotlin.math.floor

object CadenceModel {
    private val speeds = doubleArrayOf(0.1, 0.3, 0.5, 0.8, 1.0, 1.5, 2.0, 2.8, 3.0, 4.0, 5.0, 5.5)
    private val spm = doubleArrayOf(0.0, 45.0, 70.0, 95.0, 107.0, 125.0, 144.0, 160.0, 163.0, 180.0, 190.0, 195.0)

    fun stepsPerMinute(speed: Double): Double {
        if (!speed.isFinite() || speed <= speeds.first() || speed > speeds.last()) return 0.0
        val i = speeds.indexOfFirst { it >= speed }
        val fraction = (speed - speeds[i - 1]) / (speeds[i] - speeds[i - 1])
        return spm[i - 1] + fraction * (spm[i] - spm[i - 1])
    }
}

object StepGate {
    const val JOYSTICK_TIMEOUT_MS = 3_000L
    const val MIN_SPEED = 0.1

    fun phase(config: SpoofConfig): MotionPhase =
        when {
            config.motionPhase != MotionPhase.UNKNOWN -> config.motionPhase
            config.isRouteMode -> MotionPhase.ROUTE
            config.simMode == SpoofConfig.SIM_MODE_JOYSTICK -> MotionPhase.MANUAL
            else -> MotionPhase.STATIC
        }

    fun eligible(config: SpoofConfig): Boolean {
        if (!config.active || !config.enableStepSimulation || config.startTimestamp <= 0L) return false
        if (CadenceModel.stepsPerMinute(config.speedMs) == 0.0) return false
        if (!onFoot(config.motionPreset.ifBlank { config.simMode })) return false
        return when (phase(config)) {
            // A stale walking preset must not override a non-pedestrian route mode.
            MotionPhase.ROUTE -> config.isRouteMode && onFoot(config.simMode) && config.routePoints.size >= 2
            MotionPhase.MANUAL ->
                !config.isRouteMode && config.simMode == SpoofConfig.SIM_MODE_JOYSTICK
            else -> false
        }
    }

    private fun onFoot(mode: String) = mode == "WALKING" || mode == "RUNNING" || mode == "CUSTOM"
}

data class StepSnapshot(
    val total: Double,
    val moving: Boolean,
    val speedMs: Double,
    val nowMs: Long,
) {
    val count: Long get() = floor(total).toLong()
}

/**
 * The publisher settles the previous segment exactly once. Readers only evaluate the
 * published segment, so sampling, late registration and config retries cannot add steps.
 */
object StepEngine {
    // More than two minutes even at the maximum allowed cadence with noise.
    private const val HISTORY_STEPS = 512

    fun transition(
        previous: SpoofConfig?,
        requested: SpoofConfig,
        nowMs: Long,
        wallMs: Long,
        bootCount: Int,
        effectiveMs: Long? = null,
    ): SpoofConfig {
        val anchor = previous?.stepAnchor
        val sameBoot = anchor != null && anchor.bootCount == bootCount &&
            anchor.publishedElapsedMs in anchor.elapsedMs..nowMs
        val lineage = anchor?.lineage?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val revision = (previous?.motionRevision ?: 0L) + 1L
        val sessionId = when {
            !requested.active -> ""
            requested.motionSessionId.isBlank() || previous?.active == false ->
                UUID.randomUUID().toString()
            else -> requested.motionSessionId
        }
        val sameSession = sameBoot && previous.motionSessionId == sessionId
        val sameSegment = sameSession && previous.startTimestamp == requested.startTimestamp &&
            previous.isRouteMode == requested.isRouteMode && previous.simMode == requested.simMode
        val sameEpoch = sameSession && previous.enableStepSimulation == requested.enableStepSimulation
        // An unrelated patch (e.g. an address lookup) may win the write lock before a
        // pending pause. Advancing the motion anchor here would erase that pause boundary.
        if (sameSegment && sameEpoch && effectiveMs == null && sameMotion(previous, requested)) {
            return requested.copy(
                motionSessionId = sessionId,
                motionRevision = revision,
                stepAnchor = anchor.copy(lineage = lineage, publishedElapsedMs = nowMs),
            )
        }

        // A delayed write ends the old segment at the input edge. The new segment starts
        // there too, so projecting to now includes any movement while the writer waited.
        val boundary = (effectiveMs ?: nowMs).coerceIn(if (sameBoot) anchor.elapsedMs else 0L, nowMs)
        val total = if (sameBoot) snapshot(previous, boundary).total else 0.0
        val times = if (sameEpoch) settledSteps(previous, total.toLong(), boundary) else emptyList()
        val lastStepMs = when {
            !sameBoot -> boundary
            total.toLong() == anchor.total.toLong() -> anchor.lastStepMs
            times.isNotEmpty() -> times.last()
            else -> timeOfStep(previous, total.toLong(), boundary)
        }
        val motionStart = when {
            // A joystick refresh can repeat the wall timestamp after a clock change.
            // A step-only toggle changes epoch and must not extend the joystick timeout.
            effectiveMs != null && sameEpoch -> boundary
            sameSegment -> anchor.motionStartMs
            effectiveMs != null -> boundary
            // Convert the wall timestamp only on entering a segment. Never rebase for
            // unrelated patches (e.g. radio data or a step toggle after a clock change).
            else -> nowMs - (wallMs - requested.startTimestamp.coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        return requested.copy(
            motionSessionId = sessionId,
            motionRevision = revision,
            stepAnchor = StepAnchor(
                elapsedMs = boundary,
                total = if (sameSession && requested.active) total else floor(total),
                bootCount = bootCount,
                epoch = if (sameEpoch) anchor.epoch else revision,
                motionStartMs = motionStart,
                lastStepMs = lastStepMs,
                recentStepTimesMs = times,
                lineage = lineage,
                publishedElapsedMs = nowMs,
            ),
        )
    }

    private fun sameMotion(a: SpoofConfig, b: SpoofConfig): Boolean =
        a.active == b.active && a.motionPhase == b.motionPhase && a.motionPreset == b.motionPreset &&
            a.speedMs == b.speedMs && a.realismLevel == b.realismLevel &&
            a.speedFluctuationPct == b.speedFluctuationPct &&
            a.routeDistanceOffset == b.routeDistanceOffset && a.stopAtDestination == b.stopAtDestination &&
            a.routePoints == b.routePoints

    private fun settledSteps(config: SpoofConfig, count: Long, boundary: Long): List<Long> {
        val anchor = requireNotNull(config.stepAnchor)
        val previousCount = anchor.total.toLong()
        val added = (count - previousCount).coerceIn(0L, HISTORY_STEPS.toLong()).toInt()
        if (added == 0) return anchor.recentStepTimesMs
        val saved = anchor.recentStepTimesMs
        val keep = minOf(saved.size, HISTORY_STEPS - added)
        return buildList(keep + added) {
            for (i in saved.size - keep until saved.size) add(saved[i])
            for (step in count - added + 1..count) add(timeOfStep(config, step, boundary))
        }
    }

    // Cache only immutable inputs. Duplicate construction during a race has no side effects.
    @Volatile private var cached: Segment? = null
    private fun segment(config: SpoofConfig): Segment =
        cached?.takeIf { it.config === config } ?: Segment(config).also { cached = it }

    fun snapshot(config: SpoofConfig, nowMs: Long): StepSnapshot = segment(config).at(nowMs)

    /** Count at the dispatch cutoff, even when a newer checkpoint is already active. */
    fun countAt(config: SpoofConfig, cutoffMs: Long): Long {
        val anchor = config.stepAnchor ?: return 0L
        if (cutoffMs >= anchor.elapsedMs) return snapshot(config, cutoffMs).count
        val times = anchor.recentStepTimesMs
        val index = times.binarySearch(cutoffMs)
        val passed = if (index < 0) index.inv() else index + 1
        return (anchor.total.toLong() - times.size + passed).coerceAtLeast(0L)
    }

    /** First crossing millisecond, capped by nowMs. Zero means settled history expired. */
    fun timeOfStep(config: SpoofConfig, step: Long, nowMs: Long): Long {
        val anchor = config.stepAnchor ?: return nowMs
        val settled = anchor.total.toLong()
        if (step <= settled) {
            val times = anchor.recentStepTimesMs
            val offset = settled - step
            if (offset !in 0L until times.size.toLong()) return 0L
            return times[times.lastIndex - offset.toInt()].coerceAtMost(nowMs)
        }
        val segment = segment(config)
        var lo = anchor.elapsedMs
        var hi = nowMs
        if (lo >= hi || segment.at(hi).count < step) return hi
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (segment.at(mid).count >= step) hi = mid else lo = mid + 1
        }
        return lo
    }

    private class Segment(val config: SpoofConfig) {
        private val anchor = config.stepAnchor
        private val manual = StepGate.phase(config) == MotionPhase.MANUAL
        private val session = MotionRealism.session(
            config.startTimestamp, config.realismLevel, config.speedFluctuationPct
        )
        private val cadence = CadenceModel.stepsPerMinute(config.speedMs)
        private val end = endTime()
        private val start = anchor?.let { seconds(it.elapsedMs).coerceAtMost(end) } ?: 0.0
        private val baseline = session.steps(cadence, start)
        private val nearThreshold = !manual &&
            config.speedMs * (1 - session.speedFluctuationPct / 100.0) <= StepGate.MIN_SPEED

        private fun seconds(ms: Long): Double =
            ((ms - requireNotNull(anchor).motionStartMs) / 1000.0).coerceAtLeast(0.0)

        private fun endTime(): Double {
            if (anchor == null || !StepGate.eligible(config)) return 0.0
            if (manual) return StepGate.JOYSTICK_TIMEOUT_MS / 1000.0
            val path = RoutePath(config.routePoints)
            if (!path.isValid) return 0.0
            if (!config.stopAtDestination) return Double.POSITIVE_INFINITY
            val remaining = path.totalDistance - config.routeDistanceOffset.coerceAtLeast(0.0)
            if (remaining <= 0.0 || !remaining.isFinite()) return 0.0
            var lo = 0.0
            var hi = remaining / (config.speedMs * (1 - session.speedFluctuationPct / 100.0))
            repeat(52) {
                val mid = (lo + hi) / 2
                if (session.distance(config.speedMs, mid) < remaining) lo = mid else hi = mid
            }
            return hi
        }

        private fun speed(t: Double) =
            if (manual) config.speedMs else session.speed(config.speedMs, t)

        fun at(nowMs: Long): StepSnapshot {
            if (anchor == null || nowMs < anchor.elapsedMs)
                return StepSnapshot(0.0, false, 0.0, nowMs)
            if (end <= start) return StepSnapshot(anchor.total, false, 0.0, nowMs)
            val elapsed = seconds(nowMs)
            val t = elapsed.coerceAtMost(end)
            val actual = if (elapsed < end) speed(t) else 0.0
            val delta = if (nearThreshold) gatedSteps(t) else session.steps(cadence, t) - baseline
            // Remove rounding drift at exact integer boundaries after many short segments.
            val sum = anchor.total + delta.coerceAtLeast(0.0)
            val rounded = kotlin.math.round(sum)
            val total = if (kotlin.math.abs(rounded - sum) < 1e-9) rounded else sum
            return StepSnapshot(total, actual > StepGate.MIN_SPEED, actual, nowMs)
        }

        // Only exceptionally slow routes can cross the threshold due to speed noise.
        // Integrate active portions on a fixed grid, independent of the consumer's poll rate.
        // Retain one prefix per minute and cache seconds for the last 64 queried minutes.
        // Settling hundreds of crossings by binary search then integrates at most one
        // fractional second per lookup once the prefixes are available.
        private val minutes by lazy { arrayListOf(0.0) }
        private class Minute {
            val seconds = DoubleArray(61)
            var filled = 0
        }
        private val recentMinutes by lazy { LinkedHashMap<Int, Minute>(64, 0.75f, true) }

        @Synchronized
        private fun gatedSteps(to: Double): Double {
            val minute = ((to - start) / 60.0).toInt()
            while (minutes.size <= minute) {
                minutes.add(minutes.last() + partialMinute(minutes.lastIndex, 60.0))
            }
            val elapsed = (to - (start + minute * 60.0)).coerceIn(0.0, 60.0)
            return minutes[minute] + partialMinute(minute, elapsed)
        }

        private fun partialMinute(index: Int, elapsed: Double): Double {
            val base = start + index * 60.0
            val second = elapsed.toInt()
            if (second == 0) return integrate(base, base + elapsed)
            val minute = recentMinutes.getOrPut(index) {
                if (recentMinutes.size >= 64) recentMinutes.remove(recentMinutes.keys.first())
                Minute()
            }
            while (minute.filled < second) {
                val i = minute.filled
                minute.seconds[i + 1] = minute.seconds[i] + integrate(base + i, base + i + 1)
                minute.filled++
            }
            return minute.seconds[second] + integrate(base + second, base + elapsed)
        }

        private fun integrate(from: Double, to: Double): Double {
            var a = from
            var sum = 0.0
            while (a < to) {
                val b = minOf(a + 0.25, to)
                sum += activeInterval(a, b)
                a = b
            }
            return sum
        }

        private fun activeInterval(a: Double, b: Double): Double {
            if (b <= a) return 0.0
            val moving = speed(a) > StepGate.MIN_SPEED
            if (moving == (speed(b) > StepGate.MIN_SPEED))
                return if (moving) session.steps(cadence, b) - session.steps(cadence, a) else 0.0
            var lo = a
            var hi = b
            repeat(16) {
                val mid = (lo + hi) / 2
                if ((speed(mid) > StepGate.MIN_SPEED) == moving) lo = mid else hi = mid
            }
            return if (moving) session.steps(cadence, hi) - session.steps(cadence, a)
                else session.steps(cadence, b) - session.steps(cadence, hi)
        }
    }
}
