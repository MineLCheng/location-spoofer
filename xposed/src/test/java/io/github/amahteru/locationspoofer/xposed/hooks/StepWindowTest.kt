package io.github.amahteru.locationspoofer.xposed.hooks

import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.StepEngine
import org.junit.Assert.*
import org.junit.Test

class StepWindowTest {
    private val route = StepEngine.transition(null, SpoofConfig(
        active = true, isRouteMode = true, startTimestamp = 10_000L,
        simMode = "WALKING", motionPreset = "WALKING", motionPhase = MotionPhase.ROUTE,
        speedMs = 1.5, routePoints = listOf(LatLng(0.0, 0.0), LatLng(0.0, 0.01)),
    ), 0, 10_000, 1)
    private val initial = StepCursor(route.motionSessionId, route.stepAnchor!!.epoch, 0, 0)

    private fun pause(config: SpoofConfig, at: Long, written: Long = at) =
        StepEngine.transition(config, config.copy(motionPhase = MotionPhase.PAUSED),
            written, 10_000 + written, 1, at)

    private fun window(config: SpoofConfig, now: Long) =
        StepWindow(config, StepEngine.snapshot(config, now))

    private fun drain(frame: StepWindow): List<StepCursor> = buildList {
        while (size < frame.count) {
            val batch = frame.batch(lastOrNull() ?: initial, false)
            assertTrue(batch.size in 1..32)
            addAll(batch)
        }
    }

    @Test fun delayedPauseCancelsSpeculativeStepForBothExistingAndNewListeners() {
        val pending = window(route, 480)
        assertEquals(0L, pending.count)
        assertEquals(StepWindow.SETTLE_MS, pending.nextDelayMs)
        assertTrue(pending.batch(initial, false).isEmpty())
        val stop = pause(route, 470, 501)
        val paused = window(stop, 11_000)
        assertEquals(0L, paused.count)
        assertEquals(Long.MAX_VALUE, paused.nextDelayMs)
        val late = initial.copy(timeMs = 10_000)
        assertEquals(0L, paused.batch(late, true).single().count)
        val resumed = StepEngine.transition(stop, route.copy(startTimestamp = 21_000),
            11_000, 21_000, 1)
        val after = window(resumed, 11_300)
        assertEquals(11_010L, after.batch(initial, false).single().timeMs)
        assertEquals(after.batch(initial, false), after.batch(late, false))
        assertEquals(1L, after.batch(late, true).last().count)
    }

    @Test fun registrationDuringPropagationNeverExposesCancelledBaseline() {
        val registered = initial.copy(count = 1, timeMs = 490)
        assertNull(window(route, 491).readyCursor(registered))
        val paused = window(pause(route, 470, 501), 510)
        val corrected = requireNotNull(paused.readyCursor(registered))
        assertEquals(0L, paused.batch(corrected, true).single().count)
        assertTrue(paused.batch(corrected, false).isEmpty())
        val uninterrupted = window(route, 700)
        assertEquals(registered, uninterrupted.readyCursor(registered))
        assertTrue(uninterrupted.batch(registered, false).isEmpty())
    }

    @Test fun stalledHandlerPreservesTheWholePauseGapAndFinalCounterTimestamp() {
        val resumed = StepEngine.transition(pause(route, 1000),
            route.copy(startTimestamp = 21_000), 11_000, 21_000, 1)
        val frame = window(pause(resumed, 12_000), 13_000)
        val detector = drain(frame)
        assertEquals(listOf(480L, 960L, 11_440L, 11_920L), detector.map { it.timeMs })
        assertEquals(listOf(initial.copy(initial = false), detector.last()), frame.batch(initial, true))
        assertTrue(frame.batch(detector.last(), false).isEmpty())
    }

    @Test fun fullMinuteBacklogDrainsInOrderBeyondFirstHandlerBatch() {
        val frame = window(pause(route, 60_000), 60_001)
        val detector = drain(frame)
        assertEquals((1L..125L).map { it * 480 }, detector.map { it.timeMs })
        assertEquals(detector.last(), frame.batch(initial, true).last())
    }

    @Test fun olderThanHistoryStillDeliversOnePulsePerStepWithIncreasingTimestamps() {
        val frame = window(pause(route, 300_000), 310_000)
        val detector = drain(frame)
        assertEquals((1L..625L).toList(), detector.map { it.count })
        assertTrue(detector.zipWithNext().all { (a, b) -> b.timestampNanos > a.timestampNanos })
        assertEquals(300_000L, detector.last().timeMs)
        assertEquals(detector.last(), frame.batch(initial, true).last())
    }

    @Test fun expiredJoystickStillWakesOnceForItsFinalSettledCrossing() {
        val manual = route.copy(isRouteMode = false, simMode = SpoofConfig.SIM_MODE_JOYSTICK,
            motionPhase = MotionPhase.MANUAL)
        val expiry = window(manual, 3000)
        assertEquals(5L, expiry.count)
        assertEquals(80L, expiry.nextDelayMs)
        val settled = window(manual, 3080)
        assertEquals(2880L, drain(settled).last().timeMs)
        assertEquals(Long.MAX_VALUE, settled.nextDelayMs)
    }

    @Test fun transientSpeedDipDoesNotParkTheWorkerForever() {
        val dip = StepEngine.snapshot(route, 0).copy(moving = false, speedMs = 0.099)
        assertTrue(StepWindow(route, dip).nextDelayMs in 1..250L)
    }
}
