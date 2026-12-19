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

    @Test fun delayedPauseAndResumeUseMonotonicInputTimesAcrossOtherPatches() {
        val walk = start()
        // The geocoder wins the lock after the user pressed pause at 1 s.
        val patch = change(walk, 2_000, walk.copy(mockWifi = false))
        assertEquals(2_000L, patch.stepAnchor!!.publishedElapsedMs)
        val paused = StepEngine.transition(
            patch, patch.copy(motionPhase = MotionPhase.PAUSED, startTimestamp = wall + 1_000),
            nowMs = 3_400, wallMs = wall + 3_400, bootCount = 1, effectiveMs = 1_000,
        )
        assertEquals(at(walk, 1_000).total, at(paused, 11_000).total, 0.0)
        assertEquals(2L, at(paused, 3_400).count)
        // A concurrent wall-clock change must not make the resume late or early.
        val resumed = StepEngine.transition(
            paused, walk.copy(startTimestamp = wall + 11_000),
            nowMs = 13_400, wallMs = wall + 600_000, bootCount = 1, effectiveMs = 11_000,
        )
        assertEquals(11_000L, resumed.stepAnchor!!.motionStartMs)
        assertEquals(13_400L, resumed.stepAnchor.publishedElapsedMs)
        assertEquals(8L, at(resumed, 14_000).count)
        assertEquals(11_440L, StepEngine.timeOfStep(resumed, 3, 14_000))
    }

    @Test fun queuedInputEdgesDoNotProjectPastTheNextEdgeOrRefreshExpiredJoystick() {
        val walk = start()
        fun edge(old: SpoofConfig, next: SpoofConfig, ms: Long) = StepEngine.transition(
            old, next.copy(motionSessionId = old.motionSessionId, startTimestamp = wall + ms),
            nowMs = 20_000, wallMs = wall + 20_000, bootCount = 1, effectiveMs = ms,
        )
        val paused = edge(walk, walk.copy(motionPhase = MotionPhase.PAUSED), 1_000)
        val manual = edge(paused, manual("WALKING"), 10_000)
        assertFalse(at(manual, 20_000).moving)
        assertEquals(8L, at(manual, 20_000).count)
        val released = edge(manual, manual("WALKING").copy(speedMs = 0.0), 11_000)
        assertEquals(4L, at(released, 20_000).count)
        assertEquals(listOf(480L, 960L, 10_440L, 10_920L), released.stepAnchor!!.recentStepTimesMs)
    }

    @Test fun repeatedWallTimestampRefreshesJoystickButStepTogglesDoNot() {
        val initial = start(manual("RUNNING"))
        fun write(old: SpoofConfig, ms: Long, enabled: Boolean) = StepEngine.transition(
            old, old.copy(enableStepSimulation = enabled),
            nowMs = ms + 100, wallMs = wall, bootCount = 1, effectiveMs = ms,
        )
        val refresh = write(initial, 2_200, true)
        val off = write(refresh, 2_500, false)
        val resumed = write(off, 4_000, true)
        assertEquals(2_200L, resumed.stepAnchor!!.motionStartMs)
        assertTrue(at(resumed, 5_199).moving)
        assertFalse(at(resumed, 5_200).moving)
        assertEquals(3.7 * 125.0 / 60.0, at(resumed, 8_000).total, 1e-9)
    }

    @Test fun settledTimestampsAndDispatchCutoffSurviveMultiplePausesAndSerialization() {
        val walk = start()
        val paused = change(walk, 1_000, walk.copy(motionPhase = MotionPhase.PAUSED))
        val resumed = change(paused, 11_000, walk.copy(startTimestamp = wall + 11_000))
        val stopped = change(resumed, 12_000, paused)
        val wire = Json.decodeFromString<SpoofConfig>(Json.encodeToString(stopped))
        val expected = listOf(480L, 960L, 11_440L, 11_920L)
        assertEquals(expected, wire.stepAnchor!!.recentStepTimesMs)
        assertEquals(2L, StepEngine.countAt(wire, 8_000))
        for ((i, ms) in expected.withIndex()) {
            val step = i + 1L
            assertEquals(ms, StepEngine.timeOfStep(wire, step, 14_000))
            assertEquals(step - 1, StepEngine.countAt(wire, ms - 1))
            assertEquals(step, StepEngine.countAt(wire, ms))
        }
    }

    @Test fun historyIsBoundedAndOnlyTracksThisEpoch() {
        val walk = start(route.copy(realismLevel = 3, speedFluctuationPct = 25))
        val paused = change(walk, 600_000, walk.copy(motionPhase = MotionPhase.PAUSED))
        val total = at(walk, 600_000).count
        val anchor = paused.stepAnchor!!
        assertEquals(512, anchor.recentStepTimesMs.size)
        assertEquals(0L, StepEngine.timeOfStep(paused, total - 512, 600_000))
        for (step in total - 511..total) {
            val ms = StepEngine.timeOfStep(paused, step, 600_000)
            assertEquals(step - 1L, at(walk, ms - 1).count)
            assertEquals(step, at(walk, ms).count)
        }
        val disabled = change(paused, 601_000, paused.copy(enableStepSimulation = false))
        assertTrue(disabled.stepAnchor!!.recentStepTimesMs.isEmpty())
        assertEquals(total, StepEngine.countAt(disabled, 600_950))
    }

    @Test fun lineageSurvivesSessionSwitchRebootAndLegacyMigration() {
        val first = start()
        val stopped = change(first, 1_000, SpoofConfig())
        val second = change(stopped, 5_000, route.copy(startTimestamp = wall + 5_000))
        val reboot = StepEngine.transition(second, second, 100L, wall + 8_000, 2)
        val lineage = first.stepAnchor!!.lineage
        assertTrue(lineage.isNotBlank())
        assertEquals(lineage, reboot.stepAnchor!!.lineage)
        assertEquals(0L, at(reboot, 100).count)
        assertTrue(reboot.stepAnchor.recentStepTimesMs.isEmpty())
        val legacy = first.copy(stepAnchor = first.stepAnchor.copy(lineage = ""))
        val migrated = change(legacy, 1_000, legacy)
        assertTrue(migrated.stepAnchor!!.lineage.isNotBlank())
        assertNotEquals(lineage, migrated.stepAnchor.lineage)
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
            assertFalse(at(start(route.copy(simMode = mode, motionPreset = "WALKING")), 1_000).moving)
            assertFalse(at(start(route.copy(simMode = "WALKING", motionPreset = mode)), 1_000).moving)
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

    @Test fun longNoisyRouteAtMinimumSpeedKeepsAccurateSettledTimes() {
        val c = start(route.copy(speedMs = 0.14, speedFluctuationPct = 30, realismLevel = 3))
        val paused = change(c, 3_600_000, c.copy(motionPhase = MotionPhase.PAUSED))
        val total = at(c, 3_600_000).count
        assertTrue(total > 512)
        for (step in total - 511..total step 17) {
            val ms = StepEngine.timeOfStep(paused, step, 3_600_000)
            assertEquals(step - 1L, at(c, ms - 1).count)
            assertEquals(step, at(c, ms).count)
        }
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
