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
        when (config.motionPreset.ifBlank { config.simMode }) {
            "WALKING", "RUNNING", "CUSTOM" -> Unit
            else -> return false
        }
        return when (phase(config)) {
            MotionPhase.ROUTE -> config.isRouteMode && config.routePoints.size >= 2
            MotionPhase.MANUAL ->
                !config.isRouteMode && config.simMode == SpoofConfig.SIM_MODE_JOYSTICK
            else -> false
        }
    }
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
    fun transition(
        previous: SpoofConfig?,
        requested: SpoofConfig,
        nowMs: Long,
        wallMs: Long,
        bootCount: Int,
    ): SpoofConfig {
        val anchor = previous?.stepAnchor
        val sameBoot = anchor != null && anchor.bootCount == bootCount && anchor.elapsedMs <= nowMs
        val total = if (sameBoot) snapshot(requireNotNull(previous), nowMs).total else 0.0
        // A config patch during a pause must not move the last footfall into the pause.
        val lastStepMs = when {
            !sameBoot -> nowMs
            total.toLong() == anchor.total.toLong() -> anchor.lastStepMs
            else -> timeOfStep(previous, total.toLong(), nowMs)
        }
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
        val motionStart = if (sameSegment) {
            requireNotNull(anchor).motionStartMs
        } else {
            // Convert the wall timestamp only on entering a segment. Never rebase for
            // unrelated patches (e.g. radio data or a step toggle after a clock change).
            nowMs - (wallMs - requested.startTimestamp.coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        val epoch = if (sameSession && previous.enableStepSimulation == requested.enableStepSimulation)
            requireNotNull(anchor).epoch else revision
        return requested.copy(
            motionSessionId = sessionId,
            motionRevision = revision,
            stepAnchor = StepAnchor(
                nowMs, if (sameSession && requested.active) total else floor(total),
                bootCount, epoch, motionStart, lastStepMs
            ),
        )
    }

    // Cache only immutable inputs. Duplicate construction during a race has no side effects.
    @Volatile private var cached: Segment? = null
    private fun segment(config: SpoofConfig): Segment =
        cached?.takeIf { it.config === config } ?: Segment(config).also { cached = it }

    fun snapshot(config: SpoofConfig, nowMs: Long): StepSnapshot = segment(config).at(nowMs)

    /** First millisecond at which the integer changed, capped by the caller's time horizon. */
    fun timeOfStep(config: SpoofConfig, step: Long, nowMs: Long): Long {
        val segment = segment(config)
        var lo = config.stepAnchor?.elapsedMs ?: nowMs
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
        // Retain one prefix per minute. Looking up a past crossing must not re-integrate
        // the full route after the dispatcher has already sampled a later time.
        private val minutes by lazy { arrayListOf(0.0) }

        @Synchronized
        private fun gatedSteps(to: Double): Double {
            val minute = ((to - start) / 60.0).toInt()
            while (minutes.size <= minute) {
                val a = start + minutes.lastIndex * 60.0
                minutes.add(minutes.last() + integrate(a, a + 60.0))
            }
            return minutes[minute] + integrate(start + minute * 60.0, to)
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
