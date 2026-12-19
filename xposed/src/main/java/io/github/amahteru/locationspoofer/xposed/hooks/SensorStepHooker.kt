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
import java.lang.reflect.Method
import java.util.Random

object SensorStepHooker {
    private class Subscription(
        val listener: SensorEventListener,
        val sensor: Sensor,
        val handler: Handler,
        val context: Context?,
        val delivery: SensorDelivery,
    ) {
        val key = sensorKey(sensor)
        val type = sensor.type
        val counter = type == Sensor.TYPE_STEP_COUNTER
        val step = counter || type == Sensor.TYPE_STEP_DETECTOR

        fun permitted(): Boolean = !step || runCatching {
            context?.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private const val CONTINUOUS_INTERVAL_MS = 40L
    private const val RELOAD_VERSION = 2
    private val simulatedTypes = setOf(
        Sensor.TYPE_STEP_COUNTER,
        Sensor.TYPE_STEP_DETECTOR,
        Sensor.TYPE_ACCELEROMETER,
        Sensor.TYPE_GYROSCOPE,
        Sensor.TYPE_ROTATION_VECTOR,
    )
    private val lock = Any()
    private val subscriptions = SensorSubscriptions<Subscription>()
    private val intercepted = mutableSetOf<Method>()
    private val synthetic = ThreadLocal<SensorEvent>()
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

    private fun sensorKey(sensor: Sensor): Any =
        runCatching { handleField?.getInt(sensor) }.getOrNull() ?: sensor

    private fun wakeWorker() = (XposedHelpers.module as? LocationHooker)?.wakeMotionWorker()

    private fun reportFailure(reason: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastFailureMs < 10_000L) return
            lastFailureMs = now
        }
        XposedBridge.log("[Step] $reason")
    }

    /** Intercept the single framework implementation to avoid nested registerListener overloads. */
    fun hookSensorStepSimulation(classLoader: ClassLoader) {
        val manager = XposedHelpers.findClassIfExists(
            "android.hardware.SystemSensorManager", classLoader
        ) ?: return
        val unregister = XposedHelpers.hookAllMethods(manager, "unregisterListenerImpl") { chain, _ ->
            val result = chain.proceed(chain.args.toTypedArray())
            val listener = chain.args.filterIsInstance<SensorEventListener>().firstOrNull()
            if (listener != null) {
                val key = chain.args.filterIsInstance<Sensor>().firstOrNull()?.let(::sensorKey)
                if (synchronized(lock) { subscriptions.remove(listener, key) }) wakeWorker()
            }
            result
        }
        if (unregister.isEmpty()) return
        XposedHelpers.hookAllMethods(manager, "registerListenerImpl") { chain, _ ->
            // Keep the system's result and its exceptions. No virtual hardware, null-sensor
            // fallback or synthetic subscription for a rejected registration.
            val result = chain.proceed(chain.args.toTypedArray())
            if (result == true) {
                val listener = chain.args.filterIsInstance<SensorEventListener>().firstOrNull()
                val sensor = chain.args.filterIsInstance<Sensor>().firstOrNull()
                if (listener != null && sensor != null && sensor.type in simulatedTypes) {
                    runCatching {
                        val handler = chain.args.filterIsInstance<Handler>().firstOrNull()
                            ?: Handler(Looper.getMainLooper())
                        val context = applicationContext(chain.thisObject)
                        capture(Subscription(listener, sensor, handler, context, SensorDelivery()))
                    }.onFailure { reportFailure("Registration left to system: ${it.javaClass.simpleName}") }
                }
            }
            result
        }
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
            subscriptions.add(entry.listener, entry.key, entry) {
                if (!entry.permitted()) return@add false
                val factory = constructor
                if (factory == null || !intercept(entry.listener)) {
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

    /** Hook the actual (possibly inherited) callback. Never rewrite a framework event in place. */
    private fun intercept(listener: SensorEventListener): Boolean {
        val method = listener.javaClass.getMethod("onSensorChanged", SensorEvent::class.java)
        if (method in intercepted) return true
        XposedHelpers.module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val event = chain.args.firstOrNull() as? SensorEvent
                val target = chain.thisObject
                if (event != null && target != null &&
                    ownsCallback(target, event.sensor, event === synthetic.get())
                ) return null
                return chain.proceed(chain.args.toTypedArray())
            }
        })
        intercepted.add(method)
        return true
    }

    private fun ownsCallback(listener: Any, sensor: Sensor?, isSynthetic: Boolean): Boolean {
        if (sensor == null || sensor.type !in simulatedTypes) return false
        val key = sensorKey(sensor)
        val entry = synchronized(lock) {
            if (active == null) return false
            val match = subscriptions[listener, key] ?: return false
            if (!match.delivery.suppressCallback(match.step, isSynthetic)) return false
            match
        }
        if (entry.permitted()) return true
        release(entry)
        return false
    }

    private fun release(entry: Subscription) {
        val removed = synchronized(lock) {
            subscriptions[entry.listener, entry.key] === entry &&
                subscriptions.remove(entry.listener, entry.key)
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
        val samples = mutableMapOf<Int, FloatArray>()
        val session by lazy { RouteEngine.realismSession(config) }
        var hasSteps = false
        var continuous = false
        for (entry in entries) {
            if (!entry.permitted()) {
                release(entry)
                continue
            }
            if (entry.step) hasSteps = true
            else if (!frame.moving) continue
            else continuous = true

            val cursor: StepCursor
            val token: Any
            synchronized(lock) {
                if (active !== config) return Long.MAX_VALUE
                val delivery = entry.delivery
                cursor = delivery.cursor ?: continue
                if (entry.step && cursor.count >= frame.count &&
                    !(entry.counter && cursor.initial)
                ) continue
                token = delivery.reserve() ?: continue
            }

            if (entry.step) {
                val anchor = requireNotNull(config.stepAnchor)
                val batch = cursor.batch(
                    entry.counter, frame.count, now, anchor.total.toLong(), anchor.lastStepMs
                ) { StepEngine.timeOfStep(config, it, now) }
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
        if (continuous) return CONTINUOUS_INTERVAL_MS
        if (!hasSteps || !frame.moving) return Long.MAX_VALUE
        val next = StepEngine.timeOfStep(config, frame.count + 1, now + 1_000L)
        return (next - now).coerceIn(1L, 1_000L)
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
                        subscriptions[entry.listener, entry.key] === entry &&
                        StepEngine.snapshot(config, SystemClock.elapsedRealtime()).count >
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
                timestamp = timeMs * 1_000_000L
                accuracy = 3
                payload.copyInto(values)
            }
        }.getOrElse {
            reportFailure("Could not construct sensor event: ${it.javaClass.simpleName}")
            release(entry)
            return false
        }
        synchronized(lock) {
            if (active == null || subscriptions[entry.listener, entry.key] !== entry ||
                !entry.delivery.acknowledge(token, reading)
            ) return false
        }
        // The same listener hook also sees this call. Mark only this exact event and
        // thread, so an unrelated nested hardware callback cannot become a second source.
        synthetic.set(event)
        try {
            entry.listener.onSensorChanged(event)
        } catch (error: Throwable) {
            reportFailure("Listener rejected sensor event: ${error.javaClass.simpleName}")
        } finally {
            synthetic.remove()
        }
        return true
    }

    /** Only platform values and arrays may cross a module class loader boundary. */
    internal fun saveReloadState(): Array<Any?> = synchronized(lock) {
        val rows = subscriptions.snapshot().map { entry ->
            entry.delivery.invalidate()
            val saved = entry.delivery.cursor?.let {
                arrayOf<Any?>(it.session, it.epoch, it.count, it.timeMs, it.initial)
            }
            arrayOf<Any?>(entry.listener, entry.sensor, entry.handler, entry.context, saved)
        }
        arrayOf(RELOAD_VERSION, rows.toTypedArray())
    }

    internal fun clearReloadState() = synchronized(lock) {
        active = null
        subscriptions.clear()
        intercepted.clear()
    }

    internal fun restoreReloadState(value: Any?) {
        val state = value as? Array<*> ?: return
        // Old snapshots included failed registrations and fabricated sensors. Those
        // must remain on the system path until the next successful registration.
        if (state.firstOrNull() != RELOAD_VERSION) return
        val rows = state.getOrNull(1) as? Array<*> ?: return
        for (row in rows.filterIsInstance<Array<*>>()) {
            runCatching {
                val saved = row[4] as? Array<*>
                val cursor = saved?.let {
                    StepCursor(it[0] as String, it[1] as Long, it[2] as Long, it[3] as Long, it[4] as Boolean)
                }
                capture(
                    Subscription(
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
