package io.github.amahteru.locationspoofer.xposed.hooks

import java.util.WeakHashMap

/**
 * SystemSensorManager assigns one Looper to the listener's queue on first registration.
 * This also applies when the first sensor is unrelated to motion. The platform owns the
 * queue, so tracking unrelated sensors must not extend their lifetimes.
 *
 * The caller takes [lock] for native dispatch too. An asynchronous first frame can then
 * only see either a completed registration or a rejection, never a half-installed entry.
 */
internal class SensorQueueGate<H : Any> {
    val lock = Any()
    private val routes = WeakHashMap<Any, H>()

    fun <R> register(
        queue: () -> Any?,
        request: () -> R,
        firstHandler: () -> H,
        accept: (Any, H) -> Unit,
    ): R = synchronized(lock) {
        val before = queue()
        val result = request()
        if (result == true) {
            val current = queue() ?: return result
            // Do not guess the Looper for a queue that predates the module.
            val handler = routes[current] ?: if (before !== current) {
                firstHandler().also { routes[current] = it }
            } else return result
            accept(current, handler)
        }
        result
    }

    fun <R> unregister(
        queue: () -> Any?,
        request: () -> R,
        remove: (Any) -> Unit,
    ): R = synchronized(lock) {
        val before = queue()
        val result = request()
        if (before != null) {
            if (queue() !== before) routes.remove(before)
            remove(before)
        }
        result
    }

    /** Only platform queue and Handler objects cross a module class loader boundary. */
    fun save(): Map<Any, H> = routes

    fun restore(queues: Map<Any, H>) {
        routes.putAll(queues)
    }
}
