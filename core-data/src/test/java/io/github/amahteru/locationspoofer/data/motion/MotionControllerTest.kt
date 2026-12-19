package io.github.amahteru.locationspoofer.data.motion

import io.github.amahteru.locationspoofer.data.model.RoutePoint
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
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

    private class Fixture : MotionController.MotionSink {
        val config = SpoofConfig(active = true, motionSessionId = "session")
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

        override suspend fun writeMotion(
            update: MotionController.MotionUpdate,
            isCurrent: () -> Boolean,
        ) {
            writes.send(Delivery(update, isCurrent))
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
