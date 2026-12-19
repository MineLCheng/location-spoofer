package io.github.amahteru.locationspoofer.xposed.hooks

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorQueueGateTest {
    private var gate = SensorQueueGate<String>()
    private var queue: Any? = null
    private val subscriptions = SensorSubscriptions<String>()

    private fun register(sensor: Int, handler: String): Boolean = gate.register(
        queue = { queue },
        request = {
            if (queue == null) queue = Any()
            true
        },
        firstHandler = { handler },
    ) { current, route ->
        if (sensor != OTHER) subscriptions.add(current, sensor, route)
    }

    @Test
    fun firstLooperSurvivesUnrelatedSensorAndPartialRemovalUntilQueueIsDisposed() {
        register(OTHER, "worker")
        register(COUNTER, "main")
        val original = requireNotNull(queue)
        assertEquals("worker", subscriptions[original, COUNTER])
        gate.unregister({ queue }, { Unit }) { subscriptions.remove(it, COUNTER) }
        assertNull(subscriptions[original, COUNTER])
        register(DETECTOR, "second")
        assertEquals("worker", subscriptions[original, DETECTOR])
        gate.unregister({ queue }, { queue = null }) { subscriptions.remove(it, null) }
        assertNull(subscriptions[original, DETECTOR])
        assertFalse(gate.save().containsKey(original))
        register(COUNTER, "main")
        assertEquals("main", subscriptions[requireNotNull(queue), COUNTER])
    }

    @Test
    fun reloadKeepsFirstLooperIncludingChangesBetweenReloadCallbacks() {
        register(OTHER, "old")
        val state = gate.save()
        gate.unregister({ queue }, { queue = null }) { subscriptions.remove(it, null) }
        register(OTHER, "worker")
        gate = SensorQueueGate<String>().apply { restore(state) }
        register(DETECTOR, "main")
        assertEquals("worker", subscriptions[requireNotNull(queue), DETECTOR])
    }

    @Test
    fun preexistingQueueWithUnknownLooperRemainsOnSystemPath() {
        queue = Any()
        assertTrue(register(DETECTOR, "main"))
        assertTrue(subscriptions.snapshot().isEmpty())
        assertTrue(gate.save().isEmpty())
    }

    @Test
    fun failedOrThrowingRequestLeavesLiveBindingsUntouched() {
        register(COUNTER, "worker")
        val original = requireNotNull(queue)
        assertFalse(gate.register({ queue }, { false }, { error("unexpected route") }) { _, _ ->
            error("rejected duplicate")
        })
        val error = SecurityException("denied")
        val thrown = runCatching {
            gate.unregister<Unit>({ queue }, { throw error }) { subscriptions.remove(it, null) }
        }.exceptionOrNull()
        assertSame(error, thrown)
        assertEquals("worker", subscriptions[original, COUNTER])
        assertEquals("worker", gate.save()[original])
    }

    @Test
    fun asynchronousFirstNativeFrameObservesTheCompletedRegistrationDecision() {
        for (accepted in listOf(true, false)) {
            queue = null
            val current = Any()
            val started = CountDownLatch(1)
            val firstFrame = FutureTask {
                started.countDown()
                synchronized(gate.lock) { subscriptions[current, COUNTER] }
            }
            val result = gate.register(
                queue = { queue },
                request = {
                    assertTrue(Thread.holdsLock(gate.lock))
                    queue = current
                    thread(isDaemon = true) { firstFrame.run() }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    accepted
                },
                firstHandler = { "worker" },
            ) { key, route ->
                assertTrue(Thread.holdsLock(gate.lock))
                subscriptions.add(key, COUNTER, route)
            }
            assertEquals(accepted, result)
            assertEquals(if (accepted) "worker" else null, firstFrame.get(5, TimeUnit.SECONDS))
        }
    }

    private companion object {
        const val OTHER = 5
        const val DETECTOR = 18
        const val COUNTER = 19
    }
}
