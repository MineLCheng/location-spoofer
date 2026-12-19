package io.github.amahteru.locationspoofer.xposed.hooks

import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.StepEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorSubscriptionsTest {
    @Test
    fun twoDetectorsMatchCounterAcrossTenMinutesWithPauseNoiseAndDelayedPolls() {
        for (level in 0..3) {
            val route = SpoofConfig(
                active = true, simMode = "CUSTOM", speedMs = 1.5, isRouteMode = true,
                startTimestamp = 1_000, motionPhase = MotionPhase.ROUTE, realismLevel = level,
                speedFluctuationPct = if (level == 0) 0 else 10,
                routePoints = listOf(LatLng(31.0, 120.0), LatLng(31.1, 120.0)),
            )
            var c = StepEngine.transition(null, route, 0L, 1_000, 1)
            val first = StepCursor(c.motionSessionId, c.stepAnchor!!.epoch, 0, 0)
            var counter = first
            val detectors = mutableListOf(first, first)
            val received = intArrayOf(0, 0)
            fun poll(ms: Long) {
                val anchor = requireNotNull(c.stepAnchor)
                val frame = StepEngine.snapshot(c, ms)
                fun read(cursor: StepCursor, counter: Boolean) = cursor.batch(
                    counter, frame.count, ms, anchor.total.toLong(), anchor.lastStepMs
                ) { StepEngine.timeOfStep(c, it, ms) }
                counter = read(counter, true).lastOrNull() ?: counter
                for (i in detectors.indices) {
                    while (detectors[i].count < frame.count) {
                        val batch = read(detectors[i], false)
                        received[i] += batch.size
                        detectors[i] = batch.last()
                    }
                    assertEquals(counter.count, received[i].toLong())
                }
            }
            for (ms in 0L..60_000L step 400) poll(ms)
            val beforePause = counter.count
            c = StepEngine.transition(c, c.copy(motionPhase = MotionPhase.PAUSED), 60_000, 61_000, 1)
            poll(90_000)
            assertEquals(beforePause, counter.count)
            c = StepEngine.transition(c, c.copy(
                motionPhase = MotionPhase.ROUTE, startTimestamp = 91_000
            ), 90_000, 91_000, 1)
            poll(150_000)
            if (level == 0) assertEquals(250L, counter.count)
            poll(630_000)
            if (level == 0) assertEquals(1_250L, counter.count)
        }
    }

    @Test
    fun lateBatchUsesLastFootfallEvenAfterPausePatchAndResume() {
        val route = SpoofConfig(
            active = true, simMode = "WALKING", motionPhase = MotionPhase.ROUTE,
            speedMs = 1.5, isRouteMode = true, startTimestamp = 1_000,
            routePoints = listOf(LatLng(31.0, 120.0), LatLng(31.1, 120.0)),
        )
        val c = StepEngine.transition(null, route, 0, 1_000, 1)
        val paused = StepEngine.transition(c, c.copy(motionPhase = MotionPhase.PAUSED), 7_000, 8_000, 1)
        val patch = StepEngine.transition(paused, paused.copy(mockWifi = false), 30_000, 31_000, 1)
        val resumed = StepEngine.transition(patch, c.copy(startTimestamp = 38_000), 37_000, 38_000, 1)
        val anchor = requireNotNull(resumed.stepAnchor)
        val state = SensorDelivery()
        state.refresh(c.motionSessionId, anchor.epoch, 10, 4_800, true)
        val obsolete = requireNotNull(state.reserve())
        state.invalidate()
        state.refresh(resumed.motionSessionId, anchor.epoch, 14, 37_000, true)
        assertFalse(state.acknowledge(obsolete, null))
        val batch = requireNotNull(state.cursor).batch(
            false, 14, 37_000, anchor.total.toLong(), anchor.lastStepMs
        ) { error("settled step") }
        assertEquals(listOf(5_280L, 5_760L, 6_240L, 6_720L), batch.map { it.timeMs })
    }

    @Test
    fun fortyMillisecondPollingDoesNotCreateExtraStepsAcrossReload() {
        for ((speed, expected) in listOf(1.5 to 125L, 2.8 to 160L, 3.0 to 163L)) {
            val route = SpoofConfig(
                active = true, simMode = "CUSTOM", speedMs = speed, isRouteMode = true,
                startTimestamp = 1_000,
                routePoints = listOf(LatLng(31.0, 120.0), LatLng(31.1, 120.0)),
            )
            val config = StepEngine.transition(null, route, 0, 1_000, 1)
            val anchor = requireNotNull(config.stepAnchor)
            var counter = SensorDelivery()
            var detector = SensorDelivery()
            val counts = mutableListOf<Long>()
            val detected = mutableListOf<Long>()
            for (ms in 0L..60_000L step 40L) {
                if (ms == 30_000L) {
                    counter = SensorDelivery(counter.cursor)
                    detector = SensorDelivery(detector.cursor)
                }
                val frame = StepEngine.snapshot(config, ms)
                for (state in listOf(counter, detector)) {
                    state.refresh(config.motionSessionId, anchor.epoch, frame.count, ms, frame.moving)
                    assertTrue(state.suppressCallback(step = true, synthetic = false))
                    assertFalse(state.suppressCallback(step = true, synthetic = true))
                    val batch = requireNotNull(state.cursor).batch(
                        state === counter, frame.count, ms, 0, 0
                    ) { StepEngine.timeOfStep(config, it, ms) }
                    val token = requireNotNull(state.reserve())
                    for (step in batch) {
                        assertTrue(state.acknowledge(token, step))
                        if (state === counter) counts.add(step.count) else detected.add(step.timeMs)
                    }
                    assertTrue(state.complete(token))
                }
            }
            assertEquals((0L..expected).toList(), counts)
            assertEquals(expected, detected.size.toLong())
            assertTrue(detected.zipWithNext().all { (a, b) -> a < b })
            assertEquals(counts.last(), StepEngine.snapshot(config, detected.last()).count)
        }
    }

    @Test
    fun unsuccessfulCaptureNeverSuppressesRealEventsAndPauseOnlyOwnsSteps() {
        val listener = Any()
        val state = SensorDelivery()
        val subscriptions = SensorSubscriptions<SensorDelivery>()
        assertFalse(subscriptions.add(listener, 18, state) { false })
        assertNull(subscriptions[listener, 18])
        assertTrue(subscriptions.add(listener, 18, state) { true })
        assertFalse(state.suppressCallback(step = true, synthetic = false))
        state.refresh("a", 1, 0, 0, true)
        assertTrue(state.suppressCallback(step = false, synthetic = false))
        assertFalse(state.suppressCallback(step = false, synthetic = true))
        state.refresh("a", 1, 1, 500, false)
        assertTrue(state.suppressCallback(step = true, synthetic = false))
        assertFalse(state.suppressCallback(step = false, synthetic = false))
        state.refresh(null, 2, 1, 500, false)
        assertFalse(state.suppressCallback(step = true, synthetic = false))
    }

    @Test
    fun subscriptionsUseListenerIdentityAndSupportPartialRemoval() {
        data class Listener(val id: Int)
        val first = Listener(1)
        val second = Listener(1)
        val table = SensorSubscriptions<Any>()
        val counter = Any()
        val detector = Any()
        assertTrue(table.add(first, 19, counter))
        assertTrue(table.add(first, 18, detector))
        assertTrue(table.add(second, 18, Any()))
        assertFalse(table.add(first, 19, Any()))
        assertSame(counter, table[first, 19])
        assertTrue(table.remove(first, 19))
        assertNull(table[first, 19])
        assertSame(detector, table[first, 18])
        assertTrue(table.remove(first, null))
        assertEquals(1, table.snapshot().size)
        assertFalse(table.remove(first, null))
    }

    @Test
    fun delayedInitialCounterAndDetectorUseRegistrationTimeAndNeverReplayHistory() {
        val cursor = StepCursor("a", 3L, count = 100, timeMs = 50_000)
        fun StepCursor.read(counter: Boolean) = batch(counter, 103, 51_600, 0, 0) { it * 500 }
        val counter = cursor.read(true)
        val detector = cursor.read(false)
        assertEquals(listOf(100L, 103L), counter.map { it.count })
        assertEquals(listOf(101L, 102L, 103L), detector.map { it.count })
        assertEquals(listOf(50_500L, 51_000L, 51_500L), detector.map { it.timeMs })
        assertTrue(counter.last().read(true).isEmpty())
        assertTrue(detector.last().read(false).isEmpty())
    }

    @Test
    fun lateWorkerDrainsAllCrossingsInBoundedTurnsWithoutExtraCounterFrames() {
        val start = StepCursor("a", 1, 0, 0)
        var counter = start
        var detector = start
        val counts = mutableListOf<Long>()
        val steps = mutableListOf<StepCursor>()
        for (now in listOf(0L, 40L, 100L, 480L, 481L, 60_000L)) {
            val target = now / 480L
            val values = counter.batch(true, target, now, 0, 0) { it * 480L }
            counts += values.map { it.count }
            counter = values.lastOrNull() ?: counter
            while (detector.count < target) {
                val batch = detector.batch(false, target, now, 0, 0) { it * 480L }
                assertTrue(batch.size in 1..32)
                detector = batch.last()
                steps += batch
            }
        }
        assertEquals(listOf(0L, 1L, 125L), counts)
        assertEquals(counts.last() - counts.first(), steps.size.toLong())
        assertEquals((1L..125L).map { it * 480L }, steps.map { it.timeMs })
    }

    @Test
    fun oldCrossingsRemainOrderedAndEarlierThanPause() {
        val cursor = StepCursor("a", 1, 10, 5_000)
        val batch = cursor.batch(false, 14, 36_000, 14, 7_000) {
            error("Settled steps must not use the resumed segment")
        }
        assertEquals(listOf(5_500L, 6_000L, 6_500L, 7_000L), batch.map { it.timeMs })
    }

    @Test
    fun pauseCancelsOldJobsAndPreservesOnlyUnacknowledgedFinalSteps() {
        val state = SensorDelivery()
        state.refresh("a", 1, 10, 5_000, true)
        val token = requireNotNull(state.reserve())
        assertNull(state.reserve())
        val batch = requireNotNull(state.cursor).batch(false, 12, 6_000, 0, 0) { it * 500 }
        assertTrue(state.acknowledge(token, batch.first()))
        state.refresh("a", 1, 12, 6_000, false)
        assertFalse(state.acknowledge(token, batch.last()))
        val remaining = requireNotNull(state.cursor).batch(false, 12, 8_000, 12, 6_000) { 0 }
        assertEquals(listOf(12L), remaining.map { it.count })
        val fresh = requireNotNull(state.reserve())
        assertFalse(state.complete(token))
        assertTrue(state.acknowledge(fresh, remaining.single()))
        assertTrue(state.complete(fresh))
        state.refresh("a", 1, 12, 70_000, true)
        assertTrue(requireNotNull(state.cursor).batch(false, 12, 70_000, 12, 70_000) { 0 }.isEmpty())
    }

    @Test
    fun stopDisableAndSessionChangesInvalidateQueuedCallbacks() {
        val state = SensorDelivery()
        state.refresh("a", 1, 10, 5_000, true)
        val old = requireNotNull(state.reserve())
        state.refresh(null, 2, 10, 6_000, false)
        assertNull(state.cursor)
        assertNull(state.reserve())
        state.refresh("a", 3, 15, 9_000, true)
        assertFalse(state.acknowledge(old, null))
        val enabled = requireNotNull(state.reserve())
        state.refresh("a", 5, 16, 10_000, true)
        assertFalse(state.acknowledge(enabled, null))
        val restarted = requireNotNull(state.reserve())
        state.refresh("b", 5, 18, 11_000, true)
        assertFalse(state.acknowledge(restarted, null))
        assertEquals(StepCursor("b", 5, 18, 11_000), state.cursor)
    }

    @Test
    fun reloadPreservesAcknowledgedValuesAndInvalidatesOldToken() {
        val old = SensorDelivery(StepCursor("a", 7, 12, 6_000, initial = false))
        val token = requireNotNull(old.reserve())
        old.invalidate()
        val restored = SensorDelivery(old.cursor)
        restored.refresh("a", 7, 14, 7_000, true)
        assertFalse(old.acknowledge(token, null))
        assertEquals(12L, restored.cursor?.count)
        assertEquals(false, restored.cursor?.initial)
        assertEquals(listOf(13L, 14L), requireNotNull(restored.cursor)
            .batch(false, 14, 7_000, 0, 0) { it * 500 }.map { it.count })
    }
}
