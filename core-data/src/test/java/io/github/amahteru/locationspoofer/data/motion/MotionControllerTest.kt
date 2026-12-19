package io.github.amahteru.locationspoofer.data.motion

import io.github.amahteru.locationspoofer.data.model.RoutePoint
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.StepEngine
import io.github.amahteru.locationspoofer.utils.StepGate
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionControllerTest {
    private data class Delivery(
        val update: MotionController.MotionUpdate,
        val isCurrent: () -> Boolean,
    )

    private class Fixture(
        val config: SpoofConfig = SpoofConfig(active = true, motionSessionId = "session"),
    ) : MotionController.MotionSink {
        private val writes = Channel<Delivery>(Channel.UNLIMITED)
        var now = 10_000L
        var wallOffset = 1_000_000L
        val controller =
            MotionController(
                sink = this,
                realismParams = { 0 to 0 },
                clock = { now + wallOffset },
                elapsed = { now },
                autoTick = false,
            )

        override fun currentConfig() = config

        override fun enqueueMotion(
            update: MotionController.MotionUpdate,
            isCurrent: () -> Boolean,
        ) {
            writes.trySend(Delivery(update, isCurrent)).getOrThrow()
        }

        override suspend fun saveRoute(name: String, points: List<RoutePoint>) = Unit

        fun start(manual: Boolean = false, stopAtDestination: Boolean = false) {
            controller.onRouteStarted(
                points = listOf(RoutePoint(0.0, 0.0), RoutePoint(0.0, 0.0001)),
                preset = MotionController.PRESETS.first(),
                stopAtDestination = stopAtDestination,
                startTimestamp = now + wallOffset,
                startPaused = manual,
            )
        }

        fun advance(ms: Long) {
            now += ms
            controller.tick(now)
        }

        suspend fun next() = withTimeout(5_000L) { writes.receive() }

        suspend fun nextConfig(phase: MotionPhase): SpoofConfig {
            val update = next().update
            assertEquals(phase, update.phase)
            return requireNotNull(update.applyTo(config))
        }
    }

    private fun route(speed: Double = 1.5) =
        SpoofConfig(
            active = true,
            motionSessionId = "session",
            simMode = "CUSTOM",
            motionPreset = "CUSTOM",
            motionPresetSpeedMs = speed,
            motionPhase = MotionPhase.ROUTE,
            isRouteMode = true,
            speedMs = speed,
            startTimestamp = 1_010_000L,
            routePoints = listOf(LatLng(0.0, 0.0), LatLng(0.0, 0.0001)),
        )

    @Test
    fun delayedPauseAndResumeUseInputTimesRegardlessOfWriterAndWallClock() = runBlocking {
        val start = StepEngine.transition(null, route(), 10_000, 1_010_000, 1)
        val f = Fixture(start)
        f.controller.syncIfIdle(start)
        f.advance(1_000)
        f.controller.pause()
        f.wallOffset += 86_400_000
        f.advance(10_000)
        f.controller.resume()
        val pause = f.next().update
        val resume = f.next().update
        assertEquals(11_000L, pause.effectiveMs)
        assertEquals(21_000L, resume.effectiveMs)
        val paused = StepEngine.transition(
            start, requireNotNull(pause.applyTo(start)), 13_400, 1_013_400, 1, pause.effectiveMs
        )
        val resumed = StepEngine.transition(
            paused, requireNotNull(resume.applyTo(paused)), 23_400, 87_423_400, 1, resume.effectiveMs
        )
        assertEquals(2L, StepEngine.snapshot(paused, 21_000).count)
        assertEquals(8L, StepEngine.snapshot(resumed, 24_000).count)
        assertEquals(1.5, resumed.routeDistanceOffset, 0.0)
    }

    @Test
    fun processRestartPreservesPauseOffsetAndGatesReturnAndManualStartSeparately() = runBlocking {
        val running = Fixture(route())
        running.controller.syncIfIdle(running.config)
        running.advance(2_000)
        running.controller.pause()
        val paused = running.nextConfig(MotionPhase.PAUSED)
        assertEquals(3.0, paused.routeDistanceOffset, 0.0)
        val restored = Fixture(paused)
        restored.controller.syncIfIdle(paused)
        assertTrue(restored.controller.state.value.paused)
        assertEquals(1.5, restored.controller.state.value.preset.speedMs, 0.0)
        restored.controller.joystick(0.0, 0.8f)
        assertFalse(StepGate.eligible(restored.nextConfig(MotionPhase.PAUSED)))
        restored.advance(1_000)
        restored.nextConfig(MotionPhase.PAUSED)
        restored.controller.resume()
        val returning = restored.nextConfig(MotionPhase.RETURNING)
        val again = Fixture(returning.copy(speedMs = 0.0))
        again.controller.syncIfIdle(again.config)
        assertTrue(again.controller.state.value.paused)
        again.controller.resume()
        assertFalse(StepGate.eligible(again.nextConfig(MotionPhase.RETURNING)))
        again.advance(1_000)
        val resumed = again.nextConfig(MotionPhase.ROUTE)
        assertEquals(3.0, resumed.routeDistanceOffset, 0.0)
        assertTrue(StepGate.eligible(resumed))

        val manual = Fixture(paused.copy(motionPhase = MotionPhase.MANUAL))
        manual.controller.syncIfIdle(manual.config)
        manual.controller.joystick(90.0, 1f)
        assertTrue(StepGate.eligible(manual.nextConfig(MotionPhase.MANUAL)))
    }

    @Test
    fun positiveJoystickInputCrossingEitherCadenceLimitBypassesThrottling() = runBlocking {
        val f = Fixture()
        f.controller.onStaticStarted(0.0, 0.0)
        f.controller.setSpeedPreset(MotionController.SpeedPreset("CUSTOM", 10.0))
        for ((input, eligible) in listOf(0.009f to false, 0.011f to true, 0.56f to false,
            0.54f to true, 0.009f to false, 0.5f to true, Float.NaN to false)) {
            f.controller.joystick(0.0, input)
            val config = f.nextConfig(MotionPhase.MANUAL)
            assertEquals(eligible, StepGate.eligible(config))
            assertTrue(config.speedMs.isFinite())
        }
        f.controller.joystick(90.0, 0.5f)
        f.nextConfig(MotionPhase.MANUAL)
        f.controller.joystick(Double.NaN, 1f)
        val stopped = f.nextConfig(MotionPhase.MANUAL)
        assertTrue(stopped.simBearing.isFinite())
        assertEquals(0.0, stopped.speedMs, 0.0)
    }

    @Test
    fun exactCustomThresholdAndPresetSurviveManualPauseAndRestart() = runBlocking {
        val f = Fixture(route(0.1))
        f.controller.syncIfIdle(f.config)
        f.controller.pause()
        val resumed = Fixture(f.nextConfig(MotionPhase.PAUSED))
        resumed.controller.syncIfIdle(resumed.config)
        resumed.controller.resume()
        val config = resumed.nextConfig(MotionPhase.ROUTE)
        assertEquals(0.1, config.speedMs, 0.0)
        assertFalse(StepGate.eligible(config))
    }

    @Test
    fun pendingReleaseDoesNotEraseJoystickHeartbeatsOrCauseFalseTimeout() = runBlocking {
        val f = Fixture(route().copy(isRouteMode = false, motionPhase = MotionPhase.MANUAL))
        f.controller.syncIfIdle(f.config)
        f.controller.joystick(0.0, 1f)
        repeat(5) { f.advance(1_000) }
        f.controller.joystick(0.0, 0f)
        var config = f.config
        repeat(7) {
            val delivery = f.next()
            assertTrue(delivery.isCurrent())
            val update = delivery.update
            config = StepEngine.transition(
                config,
                requireNotNull(update.applyTo(config)),
                20_000,
                1_020_000,
                1,
                update.effectiveMs,
            )
        }
        assertEquals(10L, StepEngine.snapshot(config, 30_000).count)
        assertFalse(StepGate.eligible(config))
    }

    @Test
    fun staleRestoreCannotAttachRouteToANewerSession() {
        val f = Fixture(route().copy(motionSessionId = "replacement"))
        f.controller.syncIfIdle(route())
        assertEquals(MotionController.Mode.IDLE, f.controller.state.value.mode)
        f.controller.syncIfIdle(f.config)
        assertEquals(MotionController.Mode.ROUTE, f.controller.state.value.mode)
    }

    @Test
    fun rapidPauseResumePreservesBothEdgesAndElapsedDistance() = runBlocking {
        val f = Fixture()
        f.start()
        f.advance(3_000)
        f.controller.pause()
        f.advance(30_000)
        f.controller.resume()
        assertEquals(0.0, f.nextConfig(MotionPhase.PAUSED).speedMs, 0.0)
        val resumed = f.nextConfig(MotionPhase.ROUTE)
        assertEquals(4.2, resumed.routeDistanceOffset, 0.0001)
        assertEquals(f.now + f.wallOffset, resumed.startTimestamp)
        assertTrue(StepGate.eligible(resumed))
        f.advance(1_000)
        f.controller.setSpeedPreset(MotionController.PRESETS[1])
        val faster = f.nextConfig(MotionPhase.ROUTE)
        assertEquals(5.6, faster.routeDistanceOffset, 0.0001)
        assertEquals("RUNNING", faster.motionPreset)
    }

    @Test
    fun manualRouteAndPausedJoystickHaveDistinctGates() = runBlocking {
        val f = Fixture()
        f.start(manual = true)
        f.controller.joystick(90.0, 1f)
        assertTrue(StepGate.eligible(f.nextConfig(MotionPhase.MANUAL)))
        f.controller.joystick(90.0, 0f)
        assertFalse(StepGate.eligible(f.nextConfig(MotionPhase.MANUAL)))
        f.controller.resume()
        f.nextConfig(MotionPhase.ROUTE)
        f.controller.pause()
        f.nextConfig(MotionPhase.PAUSED)
        f.controller.joystick(90.0, 0.8f)
        val paused = f.nextConfig(MotionPhase.PAUSED)
        assertTrue(paused.speedMs > 0.0)
        assertFalse(StepGate.eligible(paused))
        f.advance(1_000)
        f.nextConfig(MotionPhase.PAUSED)
        f.controller.resume()
        assertFalse(StepGate.eligible(f.nextConfig(MotionPhase.RETURNING)))
        f.advance(1_000)
        assertTrue(StepGate.eligible(f.nextConfig(MotionPhase.ROUTE)))
    }

    @Test
    fun joystickCarriesThePresetEvenAtWalkingSpeeds() = runBlocking {
        val f = Fixture()
        f.controller.onStaticStarted(0.0, 0.0)
        f.controller.setSpeedPreset(MotionController.PRESETS[2])
        f.controller.joystick(0.0, 0.1f)
        val cycling = f.nextConfig(MotionPhase.MANUAL)
        assertEquals("CYCLING", cycling.motionPreset)
        assertFalse(StepGate.eligible(cycling))
        f.controller.setSpeedPreset(MotionController.PRESETS[3])
        val driving = f.nextConfig(MotionPhase.MANUAL)
        assertEquals("DRIVING", driving.motionPreset)
        assertFalse(StepGate.eligible(driving))
    }

    @Test
    fun rapidPresetChangesAndReleaseBypassPositionThrottling() = runBlocking {
        val f = Fixture()
        f.start(manual = true)
        f.controller.joystick(0.0, 1f)
        f.controller.setSpeedPreset(MotionController.SpeedPreset("CYCLING", 1.4))
        f.controller.setSpeedPreset(MotionController.SpeedPreset("DRIVING", 1.4))
        f.controller.setSpeedPreset(MotionController.PRESETS.first())
        f.controller.joystick(0.0, 0f)
        val events = List(5) { f.nextConfig(MotionPhase.MANUAL) }
        assertEquals(
            listOf("WALKING", "CYCLING", "DRIVING", "WALKING", "WALKING"),
            events.map { it.motionPreset },
        )
        assertEquals(listOf(true, false, false, true, false), events.map { StepGate.eligible(it) })
    }

    @Test
    fun arrivalIsPublishedOnceAndIgnoresWallClockJumps() = runBlocking {
        val f = Fixture()
        f.start(stopAtDestination = true)
        f.wallOffset += 86_400_000L
        f.advance(1_000)
        assertTrue(f.controller.state.value.lng < 0.0001)
        f.advance(10_000)
        val arrived = f.nextConfig(MotionPhase.ARRIVED)
        assertEquals(0.0001, arrived.lng, 0.0000001)
        assertFalse(StepGate.eligible(arrived))
        f.advance(10_000)
        f.controller.pause()
        f.nextConfig(MotionPhase.PAUSED)
        f.controller.resume()
        assertFalse(StepGate.eligible(f.nextConfig(MotionPhase.ARRIVED)))
    }

    @Test
    fun staticHoldStopAndSessionReplacementInvalidatePendingWrites() = runBlocking {
        val f = Fixture()
        f.start()
        f.controller.pause()
        val beforeHold = f.next()
        assertTrue(beforeHold.isCurrent())
        f.controller.onStaticStarted(0.0, 0.0)
        assertFalse(beforeHold.isCurrent())
        f.controller.joystick(0.0, 1f)
        val beforeStop = f.next()
        f.controller.onStopped()
        assertFalse(beforeStop.isCurrent())
        assertNull(beforeStop.update.applyTo(f.config.copy(active = false)))
        assertNull(beforeStop.update.applyTo(f.config.copy(motionSessionId = "new")))
    }
}
