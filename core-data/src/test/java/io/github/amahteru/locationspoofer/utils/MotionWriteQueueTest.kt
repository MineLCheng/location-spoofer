package io.github.amahteru.locationspoofer.utils

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionWriteQueueTest {
    @Test
    fun retryPersistsOnlyTheNewestSnapshotWithoutReplayingOlderCommands() {
        val attempts = mutableListOf<String>()
        val store = ConfigSnapshotStore {
            attempts += it
            when (attempts.size) {
                1 -> false
                2 -> error("disk unavailable")
                else -> true
            }
        }
        store.save("paused")
        assertTrue(store.pending)
        store.save("stopped")
        assertTrue(store.pending)
        store.retry()
        assertFalse(store.pending)
        store.retry()
        assertEquals(listOf("paused", "stopped", "stopped"), attempts)
    }

    @Test
    fun blockedWriterKeepsToggleAndMotionEdgesInOrderAcrossFailures() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val mutex = Mutex(locked = true)
            val events = mutableListOf<String>()
            val queue = MotionWriteQueue(scope, mutex) { events += "failure" }
            queue.enqueue { events.add("pause") }
            queue.enqueue { events.add("off") }
            queue.enqueue { error("write error") }
            queue.enqueue { events.add("on") }
            queue.enqueue { events.add("resume") }
            yield()
            assertTrue(events.isEmpty())
            mutex.unlock()
            val result = withTimeout(5_000) {
                queue.submit {
                    events += "stop"
                    false
                }
            }
            assertFalse(result)
            assertEquals(listOf("pause", "off", "failure", "on", "resume", "stop"), events)
        } finally {
            scope.cancel()
        }
    }
}
