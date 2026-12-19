package io.github.amahteru.locationspoofer.xposed.hooks

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.StepEngine
import io.github.amahteru.locationspoofer.utils.StepSnapshot
import io.github.amahteru.locationspoofer.xposed.LocationHooker
import io.github.amahteru.locationspoofer.xposed.utils.RouteEngine
import io.github.amahteru.locationspoofer.xposed.utils.XposedBridge
import io.github.amahteru.locationspoofer.xposed.utils.XposedHelpers
import io.github.libxposed.api.XposedInterface
import java.util.Random
import java.util.concurrent.atomic.AtomicReference

object SensorStepHooker {
    private class Subscription(
        val queue: Any,
        val listener: SensorEventListener,
        val sensor: Sensor,
        val handler: Handler,
        val context: Context?,
        val delivery: SensorDelivery,
    ) {
        val key = requireNotNull(sensorKey(sensor))
        val type = sensor.type
        val counter = type == Sensor.TYPE_STEP_COUNTER
        val step = counter || type == Sensor.TYPE_STEP_DETECTOR

        fun permitted(): Boolean = !step || runCatching {
            context?.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private const val CONTINUOUS_INTERVAL_MS = 40L
    private const val RELOAD_VERSION = 3
    private const val QUEUE_CLASS = "android.hardware.SystemSensorManager\$SensorEventQueue"
    private const val REGISTER = "registerListenerImpl"
    private const val UNREGISTER = "unregisterListenerImpl"
    private const val DISPATCH = "dispatchSensorEvent"
    private val simulatedTypes = setOf(
        Sensor.TYPE_STEP_COUNTER,
        Sensor.TYPE_STEP_DETECTOR,
        Sensor.TYPE_ACCELEROMETER,
        Sensor.TYPE_GYROSCOPE,
        Sensor.TYPE_ROTATION_VECTOR,
    )
    private val gate = SensorQueueGate<Handler>()
    private val lock = gate.lock
    private val subscriptions = SensorSubscriptions<Subscription>()
    private var installed = false
    private var handover: Array<Any?>? = null
    private val successor = AtomicReference<XposedInterface.Hooker>()
    private val noise = Random()
    private var active: SpoofConfig? = null
    private var lastFailureMs = -10_000L
    private val handleField by lazy {
        runCatching { Sensor::class.java.getDeclaredField("mHandle").apply { isAccessible = true } }
            .getOrNull()
    }
    private val constructor by lazy {
        runCatching {
            SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun sensorKey(sensor: Sensor): Int? =
        runCatching { handleField?.getInt(sensor) }.getOrNull()

    private fun wakeWorker() = (XposedHelpers.module as? LocationHooker)?.wakeMotionWorker()

    private fun reportFailure(reason: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastFailureMs < 10_000L) return
            lastFailureMs = now
        }
        XposedBridge.log("[Step] $reason")
    }

    // Synthetic callbacks go directly to the listener. Filtering only native event queues
    // avoids intercepting an application's own calls, inherited methods or nested listeners.
    private val hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (chain.executable.name != DISPATCH) return changeRegistration(chain)
            val next = synchronized(lock) {
                val target = successor.get()
                if (target == null) {
                    val queue = chain.thisObject
                    val handle = chain.args.firstOrNull() as? Int
                    if (queue != null && handle != null && ownsCallback(queue, handle)) {
                        return null
                    }
                }
                target
            }
            // In-flight calls may have captured the old chain before replaceHook.
            // Never hold a registration lock while calling application listeners.
            return if (next == null) chain.proceed() else next.intercept(chain)
        }
    }

    fun hookSensorStepSimulation(classLoader: ClassLoader) = synchronized(lock) {
        if (installed) return@synchronized
        val manager = XposedHelpers.findClassIfExists(
            "android.hardware.SystemSensorManager", classLoader
        ) ?: return@synchronized
        val queue = XposedHelpers.findClassIfExists(QUEUE_CLASS, classLoader) ?: return@synchronized
        val hooks = mutableListOf<XposedInterface.HookHandle>()
        try {
            val methods = listOf(queue to DISPATCH, manager to UNREGISTER, manager to REGISTER)
            for ((owner, name) in methods) {
                val targets = owner.declaredMethods.filter {
                    it.name == name && (name != DISPATCH ||
                        it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType)
                }
                check(targets.isNotEmpty()) { "Missing sensor entry point: $name" }
                for (method in targets) {
                    hooks.add(XposedHelpers.module.hook(method).intercept(hooker))
                }
            }
            installed = true
        } catch (error: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            reportFailure("Could not install sensor hooks: ${error.javaClass.simpleName}")
        }
    }

    private fun changeRegistration(chain: XposedInterface.Chain): Any? {
        val manager = chain.thisObject ?: return chain.proceed()
        val listener = chain.args.firstOrNull() as? SensorEventListener ?: return chain.proceed()
        val listeners = runCatching {
            XposedHelpers.getObjectField(manager, "mSensorListeners") as? Map<*, *>
        }.getOrNull() ?: return chain.proceed()
        // AOSP can unregister a dynamic sensor while already holding mSensorListeners.
        // Take that monitor first in every path to avoid inverting its lock order.
        val next = synchronized(listeners) {
            synchronized(lock) {
                successor.get() ?: return changeRegistrationLocked(chain, manager, listener) {
                    listeners[listener]
                }
            }
        }
        return next.intercept(chain)
    }

    private fun changeRegistrationLocked(
        chain: XposedInterface.Chain,
        manager: Any,
        listener: SensorEventListener,
        queue: () -> Any?,
    ): Any? {
        val sensor = chain.args.getOrNull(1) as? Sensor
        val result = if (chain.executable.name == UNREGISTER) {
            gate.unregister(queue, { chain.proceed() }) { current ->
                val key = if (sensor != null) sensorKey(sensor) ?: return@unregister else null
                if (subscriptions.remove(current, key)) wakeWorker()
            }
        } else {
            if (sensor == null) return chain.proceed()
            gate.register(queue, { chain.proceed() }, {
                // A SensorEventListener can itself extend Handler. Only the explicit
                // handler argument selects a Looper.
                val looper = (chain.args.getOrNull(3) as? Handler)?.looper
                    ?: runCatching { XposedHelpers.getObjectField(manager, "mMainLooper") as Looper }
                        .getOrDefault(Looper.getMainLooper())
                Handler(looper)
            }) { current, handler ->
                if (sensor.type in simulatedTypes) {
                    runCatching {
                        // SystemSensorManager keys its listener map by equality. If two
                        // listeners compare equal the queue still calls its original owner.
                        val owner = runCatching {
                            XposedHelpers.getObjectField(current, "mListener") as? SensorEventListener
                        }.getOrNull() ?: listener
                        capture(Subscription(
                            current, owner, sensor, handler, applicationContext(manager), SensorDelivery()
                        ))
                    }.onFailure {
                        reportFailure("Registration left to system: ${it.javaClass.simpleName}")
                    }
                }
            }
        }
        // The framework can still invoke the old hooks between its two reload callbacks.
        handover?.let { it[1] = saveRows() }
        return result
    }

    private fun applicationContext(manager: Any?): Context? {
        val context = runCatching {
            XposedHelpers.getObjectField(requireNotNull(manager), "mContext") as Context
        }.getOrNull()
        if (context != null) return context.applicationContext ?: context
        return runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull()
    }

    private fun capture(entry: Subscription) {
        val added = synchronized(lock) {
            subscriptions.add(entry.queue, entry.key, entry) {
                if (!entry.permitted()) return@add false
                val factory = constructor
                if (factory == null) {
                    reportFailure("Sensor callback unavailable, using system events")
                    return@add false
                }
                // Validate event creation before claiming the callback.
                factory.newInstance(if (entry.step) 1 else 3)
                active?.let { config ->
                    val frame = StepEngine.snapshot(config, SystemClock.elapsedRealtime())
                    entry.refresh(config, frame)
                }
                true
            }
        }
        if (added) wakeWorker()
    }

    private fun ownsCallback(queue: Any, handle: Int): Boolean {
        if (active == null) return false
        val entry = subscriptions[queue, handle] ?: return false
        if (!entry.delivery.suppressCallback(entry.step, synthetic = false)) return false
        if (entry.permitted()) return true
        release(entry)
        return false
    }

    private fun release(entry: Subscription) {
        val removed = synchronized(lock) {
            subscriptions[entry.queue, entry.key] === entry &&
                subscriptions.remove(entry.queue, entry.key)
        }
        if (removed) wakeWorker()
    }

    private fun Subscription.refresh(config: SpoofConfig?, frame: StepSnapshot?) {
        delivery.refresh(
            config?.motionSessionId,
            config?.stepAnchor?.epoch ?: 0L,
            frame?.count ?: 0L,
            frame?.nowMs ?: 0L,
            frame?.moving == true,
        )
    }

    fun onConfigChanged(config: SpoofConfig) = synchronized(lock) {
        active = config.takeIf { it.active && it.enableStepSimulation && it.stepAnchor != null }
        val frame = active?.let { StepEngine.snapshot(it, SystemClock.elapsedRealtime()) }
        subscriptions.snapshot().forEach {
            // A reader may miss a short pause and observe two moving checkpoints.
            // Retire the old projection but keep every already acknowledged step.
            it.delivery.invalidate()
            it.refresh(active, frame)
        }
    }

    /** Return a worker delay. The 40 ms sample period belongs only to continuous sensors. */
    fun dispatchStepEvents(config: SpoofConfig): Long {
        val now = SystemClock.elapsedRealtime()
        val frame: StepSnapshot
        val entries: List<Subscription>
        synchronized(lock) {
            if (active !== config) return Long.MAX_VALUE
            entries = subscriptions.snapshot()
            if (entries.isEmpty()) return Long.MAX_VALUE
            frame = StepEngine.snapshot(config, now)
            entries.forEach { it.refresh(config, frame) }
        }
        val window = StepWindow(config, frame)
        val samples = mutableMapOf<Int, FloatArray>()
        val session by lazy { RouteEngine.realismSession(config) }
        var continuous = false
        for (entry in entries) {
            if (!entry.permitted()) {
                release(entry)
                continue
            }
            if (!entry.step) {
                if (!frame.moving) continue
                continuous = true
            }

            val cursor: StepCursor
            val token: Any
            synchronized(lock) {
                if (active !== config) return Long.MAX_VALUE
                val delivery = entry.delivery
                val registered = delivery.cursor ?: continue
                cursor = if (entry.step) window.readyCursor(registered) ?: continue else registered
                if (entry.step && cursor.count >= window.count &&
                    !(entry.counter && cursor.initial)
                ) continue
                token = delivery.reserve() ?: continue
            }

            if (entry.step) {
                val batch = window.batch(cursor, entry.counter)
                post(entry, token, batch, null, now)
            } else {
                val values = samples.getOrPut(entry.type) {
                    when (entry.type) {
                        Sensor.TYPE_ACCELEROMETER ->
                            session.accelerometer(frame.total, frame.speedMs, noise)
                        Sensor.TYPE_GYROSCOPE ->
                            session.gyroscope(frame.total, frame.speedMs, noise)
                        else -> session.rotationVector(frame.total, frame.speedMs, noise)
                    }
                }
                post(entry, token, emptyList(), values, now)
            }
        }
        // A slow route can cross the gate again without publishing a new config, even
        // when the app subscribed only to a continuous sensor.
        return if (continuous) CONTINUOUS_INTERVAL_MS else window.nextDelayMs
    }

    private fun post(
        entry: Subscription,
        token: Any,
        batch: List<StepCursor>,
        sample: FloatArray?,
        now: Long,
    ) {
        val posted = entry.handler.post {
            try {
                if (sample != null) {
                    emit(entry, token, null, now, sample)
                } else {
                    for (reading in batch) {
                        val value = if (entry.counter) reading.count.toFloat() else 1f
                        if (!emit(entry, token, reading, reading.timeMs, floatArrayOf(value))) break
                    }
                }
            } finally {
                val more = synchronized(lock) {
                    val done = entry.delivery.complete(token)
                    val config = active
                    done && entry.step && config != null &&
                        subscriptions[entry.queue, entry.key] === entry &&
                        StepWindow(config, StepEngine.snapshot(config, SystemClock.elapsedRealtime())).count >
                            (entry.delivery.cursor?.count ?: Long.MAX_VALUE)
                }
                if (more) wakeWorker()
            }
        }
        if (!posted) {
            reportFailure("Handler rejected sensor events, using system registration")
            release(entry)
        }
    }

    private fun emit(
        entry: Subscription,
        token: Any,
        reading: StepCursor?,
        timeMs: Long,
        payload: FloatArray,
    ): Boolean {
        if (!entry.permitted()) {
            release(entry)
            return false
        }
        val event = runCatching {
            requireNotNull(constructor).newInstance(payload.size).apply {
                sensor = entry.sensor
                timestamp = reading?.timestampNanos ?: (timeMs * 1_000_000L)
                accuracy = 3
                payload.copyInto(values)
            }
        }.getOrElse {
            reportFailure("Could not construct sensor event: ${it.javaClass.simpleName}")
            release(entry)
            return false
        }
        synchronized(lock) {
            if (active == null || subscriptions[entry.queue, entry.key] !== entry ||
                !entry.delivery.acknowledge(token, reading)
            ) return false
        }
        // A listener can mutate its state and then throw. Retrying the same step would
        // violate at-most-once invocation, so record the attempt before entering app code.
        try {
            entry.listener.onSensorChanged(event)
        } catch (error: Throwable) {
            reportFailure("Listener threw after dispatch attempt, not retrying: ${error.javaClass.simpleName}")
        }
        return true
    }

    private fun saveRows(): Array<Array<Any?>> = subscriptions.snapshot().map { entry ->
        entry.delivery.invalidate()
        val saved = entry.delivery.cursor?.let {
            arrayOf<Any?>(it.session, it.epoch, it.count, it.timeMs, it.initial, it.nanoOffset)
        }
        arrayOf<Any?>(entry.listener, entry.sensor, entry.handler, entry.context, saved, entry.queue)
    }.toTypedArray()

    /**
     * Keep the old native-event filter live until the new generation is ready. No module
     * objects are placed in the saved state: the successor slot is empty at this point.
     */
    internal fun saveReloadState(): Array<Any?> = synchronized(lock) {
        arrayOf<Any?>(RELOAD_VERSION, saveRows(), lock, gate.save(), successor).also {
            handover = it
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun transferHooks(
        value: Any?,
        handles: List<XposedInterface.HookHandle>,
    ): Set<XposedInterface.HookHandle> {
        if (XposedHelpers.module.apiVersion < 102) return emptySet()
        val state = value as? Array<*> ?: return emptySet()
        if (state.firstOrNull() != RELOAD_VERSION) return emptySet()
        val oldLock = state[2] ?: return emptySet()
        val previous = handles.filter { handle ->
            val method = handle.executable
            when (method.declaringClass.name) {
                QUEUE_CLASS -> method.name == DISPATCH
                "android.hardware.SystemSensorManager" -> method.name == REGISTER || method.name == UNREGISTER
                else -> false
            }
        }
        if (previous.isEmpty()) return emptySet()
        val replaced = mutableSetOf<XposedInterface.HookHandle>()
        synchronized(oldLock) {
            synchronized(lock) {
                gate.restore(state[3] as Map<Any, Handler>)
                restoreRows(state[1])
                val redirect = state[4] as AtomicReference<XposedInterface.Hooker>
                redirect.set(hooker)
                // Switch only the sensor hooks while the old generation still owns the
                // framework registrations. Other hooks are reinstalled separately.
                val replacements = mutableListOf<XposedInterface.HookHandle>()
                try {
                    for (handle in previous) {
                        replacements.add(handle.replaceHook(hooker))
                        replaced.add(handle)
                    }
                    installed = true
                } catch (error: Throwable) {
                    replacements.forEach { runCatching { it.unhook() } }
                    subscriptions.clear()
                    reportFailure("Sensor hook transfer failed: ${error.javaClass.simpleName}")
                }
            }
        }
        return replaced
    }

    private fun restoreRows(value: Any?) {
        val rows = value as? Array<*> ?: return
        for (row in rows.filterIsInstance<Array<*>>()) {
            runCatching {
                val saved = row[4] as? Array<*>
                val cursor = saved?.let {
                    StepCursor(
                        it[0] as String, it[1] as Long, it[2] as Long, it[3] as Long, it[4] as Boolean,
                        it.getOrNull(5) as? Int ?: 0,
                    )
                }
                capture(
                    Subscription(
                        requireNotNull(row[5]),
                        row[0] as SensorEventListener,
                        row[1] as Sensor,
                        row[2] as Handler,
                        row[3] as? Context,
                        SensorDelivery(cursor),
                    )
                )
            }.onFailure { reportFailure("Could not restore registration: ${it.javaClass.simpleName}") }
        }
    }
}
