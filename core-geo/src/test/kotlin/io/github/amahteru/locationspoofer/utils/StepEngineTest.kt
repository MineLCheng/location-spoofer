package io.github.amahteru.locationspoofer.utils

import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import kotlin.random.Random
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class StepEngineTest {
    private val wall = 1_700_000_000_000L
    private val origin = LatLng(31.0, 120.0)
    private val route = SpoofConfig(
        active = true, simMode = "CUSTOM", speedMs = 1.5, isRouteMode = true,
        startTimestamp = wall, motionPhase = MotionPhase.ROUTE,
        routePoints = listOf(origin, GeoMath.destination(origin, 0.0, 90.0))
    )

    private fun start(raw: SpoofConfig = route) = StepEngine.transition(null, raw, 0L, wall, 1)
    private fun change(old: SpoofConfig, ms: Long, next: SpoofConfig) =
        StepEngine.transition(old, next, ms, wall + ms, 1)
    private fun at(config: SpoofConfig, ms: Long) = StepEngine.snapshot(config, ms)

    @Test fun cadenceAnchorsAndInterpolation() {
        val points = listOf(
            0.1 to 0, 0.3 to 45, 0.5 to 70, 0.8 to 95, 1.0 to 107,
            1.5 to 125, 2.0 to 144, 2.8 to 160, 3.0 to 163, 4.0 to 180,
            5.0 to 190, 5.5 to 195
        )
        for ((speed, spm) in points)
            assertEquals(spm.toDouble(), CadenceModel.stepsPerMinute(speed), 1e-10)
        for ((a, b) in points.zipWithNext())
            assertEquals((a.second + b.second) / 2.0,
                CadenceModel.stepsPerMinute((a.first + b.first) / 2), 1e-10)
    }

    @Test fun exactCountsAndCrossingTimes() {
        for ((speed, expected) in listOf(1.5 to 125L, 2.8 to 160L, 3.0 to 163L)) {
            val config = start(route.copy(speedMs = speed))
            assertEquals(expected, at(config, 60_000).count)
            assertEquals(expected * 10, at(config, 600_000).count)
            for (step in 1..expected) {
                val t = StepEngine.timeOfStep(config, step, 60_000)
                assertEquals(step - 1, at(config, t - 1).count)
                assertEquals(step, at(config, t).count)
            }
        }
    }

    @Test fun pauseFreezesFractionAndResumeDoesNotBackfill() {
        val c = start()
        for (pauseMs in listOf(30_000L, 600_000L)) {
            val frozen = change(c, 60_123, c.copy(motionPhase = MotionPhase.PAUSED))
            val resumeAt = 60_123 + pauseMs
            assertEquals(at(c, 60_123).total, at(frozen, resumeAt).total, 0.0)
            val resumed = change(frozen, resumeAt, c.copy(startTimestamp = wall + resumeAt))
            assertEquals(250L, at(resumed, resumeAt + 59_877).count)
        }
    }

    @Test fun switchAndStopHaveDifferentSemantics() {
        val c = start()
        val disabled = change(c, 60_240, c.copy(enableStepSimulation = false))
        val enabled = change(disabled, 360_240, disabled.copy(enableStepSimulation = true))
        assertEquals(125.5, at(enabled, 360_240).total, 1e-9)
        assertNotEquals(c.stepAnchor!!.epoch, enabled.stepAnchor!!.epoch)
        val stop = change(enabled, 360_240, SpoofConfig())
        val next = change(stop, 500_000, route.copy(startTimestamp = wall + 500_000))
        assertEquals(125.0, at(next, 500_000).total, 0.0)
        assertEquals(250L, at(next, 560_000).count)
        assertNotEquals(c.motionSessionId, next.motionSessionId)
    }

    @Test fun changingSpeedSettlesTheOldSegmentEvenIfStartTimeIsUnchanged() {
        val c = start()
        val faster = change(c, 60_000, c.copy(speedMs = 3.0))
        val slower = change(faster, 120_000, faster.copy(speedMs = 1.5))
        assertEquals(125L, at(faster, 60_000).count)
        assertEquals(288L, at(slower, 120_000).count)
        assertEquals(413L, at(slower, 180_000).count)
    }

    @Test fun modeAndSpeedGate() {
        for (v in listOf(-1.0, 0.0, 0.05, 0.1, 5.50001, 10.0, Double.NaN, Double.POSITIVE_INFINITY))
            assertEquals(0.0, at(start(route.copy(speedMs = v)), 60_000).total, 0.0)
        for (mode in listOf("CYCLING", "DRIVING", "STILL", "UNKNOWN", "JOYSTICK")) {
            assertFalse(at(start(route.copy(simMode = mode)), 1_000).moving)
            assertFalse(at(start(manual(mode)), 1_000).moving)
        }
        for (phase in listOf(MotionPhase.PAUSED, MotionPhase.RETURNING, MotionPhase.STATIC, MotionPhase.ARRIVED))
            assertEquals(0L, at(start(manual("RUNNING").copy(motionPhase = phase)), 10_000).count)
        assertFalse(at(start(route.copy(routePoints = listOf(origin, origin))), 1_000).moving)
    }

    private fun manual(mode: String) = route.copy(
        simMode = SpoofConfig.SIM_MODE_JOYSTICK, motionPreset = mode, isRouteMode = false,
        motionPhase = MotionPhase.MANUAL
    )

    @Test fun joystickRefreshReleaseAndTimeout() {
        var c = start(manual("WALKING"))
        for (ms in 250L..60_000L step 250L)
            c = change(c, ms, c.copy(startTimestamp = wall + ms))
        assertEquals(125L, at(c, 60_000).count)
        assertTrue(at(c, 62_999).moving)
        assertFalse(at(c, 63_000).moving)
        assertEquals(131.25, at(c, 600_000).total, 1e-8)
        val released = change(c, 61_000, c.copy(speedMs = 0.0))
        assertEquals(at(c, 61_000).total, at(released, 600_000).total, 0.0)
    }

    @Test fun destinationClampsIntegrationButNotLoops() {
        val stop = start(route.copy(stopAtDestination = true))
        assertEquals(125.0, at(stop, 360_000).total, 1e-7)
        assertFalse(at(stop, 60_001).moving)
        val partial = start(route.copy(stopAtDestination = true, routeDistanceOffset = 45.0))
        assertEquals(62.5, at(partial, 360_000).total, 1e-7)
        assertEquals(750L, at(start(), 360_000).count)
        val closed = start(route.copy(routePoints = route.routePoints + origin))
        assertEquals(750L, at(closed, 360_000).count)
    }

    @Test fun acrossProcessesClockChangesAndBoot() {
        val c = start(route.copy(realismLevel = 2, speedFluctuationPct = 20))
        val changed = StepEngine.transition(c, c, 30_000, wall - 90_000, 1)
        val again = StepEngine.transition(changed, changed, 50_000, wall + 600_000, 1)
        val wire = Json.decodeFromString<SpoofConfig>(Json.encodeToString(again))
        assertEquals(at(c, 90_000).total, at(wire, 90_000).total, 1e-8)
        assertEquals(again.stepAnchor, wire.stepAnchor)
        val reboot = StepEngine.transition(wire, wire, 100, wall + 900_000, 2)
        assertEquals(0L, at(reboot, 100).count)
        assertNotEquals(wire.stepAnchor!!.epoch, reboot.stepAnchor!!.epoch)
        assertEquals(0L, at(c, -1).count)
    }

    @Test fun legacyPayloadAndUnrelatedPatchAreSafe() {
        val legacy = Json.decodeFromString<SpoofConfig>("""{"active":true,"simMode":"JOYSTICK","speedMs":1.5}""")
        assertFalse(at(start(legacy), 500).moving)
        val c = start(route.copy(motionPhase = MotionPhase.UNKNOWN))
        val next = change(c, 30_000, c.copy(mockWifi = false))
        assertEquals(c.stepAnchor!!.epoch, next.stepAnchor!!.epoch)
        assertEquals(125L, at(next, 60_000).count)
    }

    @Test fun noiseAndSamplingDoNotChangeIntegratedResult() {
        for (level in 0..3) {
            val c = start(route.copy(realismLevel = level, speedFluctuationPct = 25))
            val expected = MotionRealism.session(wall, level, 25).steps(125.0, 3600.0)
            var updated = c
            for (ms in 1000L..3_600_000L step 1000L)
                updated = change(updated, ms, updated)
            assertEquals(expected, at(updated, 3_600_000).total, 1e-7)
            assertEquals(expected, at(c, 3_600_000).total, 1e-7)
        }
    }

    @Test fun minimumSpeedNoiseDoesNotBackfillFrozenIntervals() {
        val c = start(route.copy(speedMs = 0.101, speedFluctuationPct = 30))
        var prior = at(c, 0)
        var frozen = 0
        for (ms in 250L..180_000L step 250L) {
            val next = at(c, ms)
            if (!prior.moving && !next.moving) {
                frozen++
                assertEquals(prior.total, next.total, 1e-10)
            }
            assertTrue(next.total >= prior.total)
            prior = next
        }
        assertTrue(frozen > 0)
    }

    @Test fun randomizedTransitionsAndPollingRemainMonotone() {
        val random = Random(1701)
        var c = start()
        var ms = 0L
        var last = 0L
        repeat(5000) {
            ms += random.nextLong(1, 60_000)
            val s = at(c, ms)
            assertTrue(s.count >= last)
            assertEquals(s, at(c, ms))
            last = s.count
            c = change(c, ms, c.copy(
                speedMs = random.nextDouble(0.3, 6.0),
                enableStepSimulation = random.nextBoolean(),
                motionPhase = if (random.nextInt(4) == 0) MotionPhase.PAUSED else MotionPhase.ROUTE,
                startTimestamp = wall + ms
            ))
            assertEquals(last, at(c, ms).count)
        }
    }
}
