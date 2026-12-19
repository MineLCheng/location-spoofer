package io.github.amahteru.locationspoofer.data.motion

import android.os.SystemClock
import android.util.Log
import io.github.amahteru.locationspoofer.data.model.RoutePoint
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.GeoMath
import io.github.amahteru.locationspoofer.utils.MotionRealism
import io.github.amahteru.locationspoofer.utils.RoutePath
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class MotionController(
    private val sink: MotionSink,
    private val realismParams: () -> Pair<Int, Int>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val autoTick: Boolean = true,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    interface MotionSink {
        fun currentConfig(): SpoofConfig?

        suspend fun writeMotion(update: MotionUpdate, isCurrent: () -> Boolean)

        suspend fun saveRoute(name: String, points: List<RoutePoint>)
    }

    data class MotionUpdate(
        val sessionId: String,
        val phase: MotionPhase,
        val preset: SpeedPreset,
        val lat: Double,
        val lng: Double,
        val bearing: Float,
        val speedMs: Double,
        val timestamp: Long,
        val route: RoutePath? = null,
        val distanceOffset: Double = 0.0,
        val stopAtDestination: Boolean = false,
    )

    enum class Mode {
        IDLE,
        STATIC,
        ROUTE,
        MANUAL,
    }

    data class SpeedPreset(val name: String, val speedMs: Double)

    data class State(
        val mode: Mode = Mode.IDLE,
        val lat: Double = 0.0,
        val lng: Double = 0.0,
        val bearing: Float = 0f,
        val hasRoute: Boolean = false,
        val paused: Boolean = false,
        val returning: Boolean = false,
        val preset: SpeedPreset = PRESETS.first(),
        val recording: Boolean = false,
        val recordedDistanceM: Double = 0.0,
        val hasPendingRecording: Boolean = false,
    ) {
        val active: Boolean
            get() = mode != Mode.IDLE

        val joystickEnabled: Boolean
            get() = active && mode != Mode.ROUTE && !returning
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tickJob: Job? = null

    private var path: RoutePath? = null
    private var stopAtDestination = false
    private var routeStartTs = 0L
    private var routeStartMs = 0L
    private var routeOffset = 0.0
    private var initialManual = false
    private var arrived = false
    private var pausePoint: LatLng? = null
    private var pauseDistance = 0.0

    @Volatile private var joyBearing = 0.0
    @Volatile private var joyIntensity = 0f
    private var lastTickTs = 0L

    private var lastWriteTs = 0L
    private var lastWrittenBearing = 0f
    private var lastWrittenSpeed = 0.0

    private val recorded = ArrayList<LatLng>()

    private var sessionId = ""
    @Volatile private var generation = 0L
    @Volatile private var latestWrite = 0L
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (job in writes) {
                try {
                    job()
                } catch (e: Exception) {
                    Log.w("LocationSpoofer", "Motion config write failed", e)
                }
            }
        }
    }

    @Synchronized
    fun onStaticStarted(lat: Double, lng: Double) {
        generation++
        sessionId = sink.currentConfig()?.motionSessionId.orEmpty()
        clearRoute()
        joyIntensity = 0f
        _state.update {
            it.copy(
                mode = Mode.STATIC,
                lat = lat,
                lng = lng,
                hasRoute = false,
                paused = false,
                returning = false,
            )
        }
        tickJob?.cancel()
        tickJob = null
    }

    @Synchronized
    fun onRouteStarted(
        points: List<RoutePoint>,
        preset: SpeedPreset,
        stopAtDestination: Boolean,
        startTimestamp: Long,
        startPaused: Boolean = false,
        distanceOffset: Double = 0.0,
    ) {
        val routePath = RoutePath(points.map { LatLng(it.lat, it.lng) })
        if (!routePath.isValid) return
        generation++
        val config = sink.currentConfig()
        sessionId = config?.motionSessionId.orEmpty()
        path = routePath
        this.stopAtDestination = stopAtDestination
        routeStartTs = startTimestamp
        routeStartMs =
            config?.stepAnchor?.motionStartMs
                ?: (elapsed() - (clock() - startTimestamp).coerceAtLeast(0L))
        routeOffset = distanceOffset
        initialManual = startPaused
        arrived = config?.motionPhase == MotionPhase.ARRIVED
        joyIntensity = 0f
        val start = routePath.points.first()
        if (startPaused) {
            pausePoint = start
            pauseDistance = 0.0
        } else {
            pausePoint = null
        }
        _state.update {
            it.copy(
                mode = if (startPaused) Mode.MANUAL else Mode.ROUTE,
                lat = start.lat,
                lng = start.lng,
                hasRoute = true,
                paused = startPaused,
                returning = false,
                preset = preset,
            )
        }
        ensureTicking()
    }

    @Synchronized
    fun onStopped() {
        generation++
        sessionId = ""
        clearRoute()
        joyIntensity = 0f
        if (_state.value.recording) finishRecording()
        _state.update {
            it.copy(mode = Mode.IDLE, hasRoute = false, paused = false, returning = false)
        }
        tickJob?.cancel()
        tickJob = null
    }

    @Synchronized
    fun syncIfIdle(activeConfig: SpoofConfig?) {
        if (_state.value.mode == Mode.IDLE && activeConfig != null && !activeConfig.isRouteMode) {
            onStaticStarted(activeConfig.lat, activeConfig.lng)
        }
    }

    @Synchronized
    fun joystick(bearing: Double, intensity: Float) {
        val s = _state.value
        if (!s.joystickEnabled) return
        if (intensity > 0f && s.mode == Mode.STATIC) {
            _state.update { it.copy(mode = Mode.MANUAL) }
            ensureTicking()
        }
        val wasMoving = joyIntensity > 0f
        joyBearing = bearing
        joyIntensity = intensity.coerceIn(0f, 1f)
        if (wasMoving != (joyIntensity > 0f)) {
            val cur = _state.value
            val now = elapsed()
            lastTickTs = now
            requestManualWrite(
                cur.lat,
                cur.lng,
                bearing.toFloat(),
                cur.preset.speedMs * joyIntensity,
                now,
            )
        }
    }

    @Synchronized
    fun pause() {
        val s = _state.value
        val routePath = path ?: return
        if (s.mode != Mode.ROUTE) return
        val now = elapsed()
        val traveled = traveledAt(now)
        val pos = routePath.positionAt(traveled, stopAtDestination)
        pauseDistance = if (pos.arrived) routePath.totalDistance else traveled
        pausePoint = LatLng(pos.lat, pos.lng)
        initialManual = false
        joyIntensity = 0f
        _state.update {
            it.copy(
                mode = Mode.MANUAL,
                lat = pos.lat,
                lng = pos.lng,
                bearing = pos.bearing,
                paused = true,
            )
        }
        requestManualWrite(pos.lat, pos.lng, pos.bearing, 0.0, now)
    }

    @Synchronized
    fun resume() {
        val s = _state.value
        val target = pausePoint ?: return
        if (!s.paused || s.returning) return
        joyIntensity = 0f
        val now = elapsed()
        if (GeoMath.distance(LatLng(s.lat, s.lng), target) < 1.0) {
            resumeRoute(now)
        } else {
            _state.update { it.copy(returning = true) }
            val bearing = GeoMath.bearing(LatLng(s.lat, s.lng), target)
            requestManualWrite(s.lat, s.lng, bearing, s.preset.speedMs, now)
        }
    }

    @Synchronized
    fun setSpeedPreset(preset: SpeedPreset) {
        val s = _state.value
        val routePath = path
        if (s.mode == Mode.ROUTE && routePath != null) {
            val now = elapsed()
            val distance = traveledAt(now)
            arrived = stopAtDestination && distance >= routePath.totalDistance
            routeOffset = if (arrived) routePath.totalDistance else distance
            routeStartMs = now
            routeStartTs = clock()
            _state.update { it.copy(preset = preset) }
            requestRouteWrite()
        } else {
            _state.update { it.copy(preset = preset) }
            if (s.mode == Mode.MANUAL && (joyIntensity > 0f || s.returning)) {
                val speed = if (s.returning) preset.speedMs else preset.speedMs * joyIntensity
                requestManualWrite(s.lat, s.lng, s.bearing, speed, elapsed())
            }
        }
    }

    fun startRecording() {
        val s = _state.value
        if (!s.active || s.recording) return
        synchronized(recorded) {
            recorded.clear()
            recorded += LatLng(s.lat, s.lng)
        }
        _state.update {
            it.copy(recording = true, recordedDistanceM = 0.0, hasPendingRecording = false)
        }
    }

    fun stopRecording() {
        if (_state.value.recording) finishRecording()
    }

    suspend fun saveRecording(name: String): Boolean {
        if (name.isBlank()) return false
        val points =
            synchronized(recorded) { recorded.map { RoutePoint(it.lat, it.lng) } }
                .takeIf { it.size >= 2 } ?: return false
        sink.saveRoute(name.trim(), points)
        discardRecording()
        return true
    }

    fun discardRecording() {
        synchronized(recorded) { recorded.clear() }
        _state.update {
            it.copy(recording = false, hasPendingRecording = false, recordedDistanceM = 0.0)
        }
    }

    private fun clearRoute() {
        path = null
        routeOffset = 0.0
        initialManual = false
        arrived = false
        pausePoint = null
    }

    private fun finishRecording() {
        val s = _state.value
        appendRecordedPoint(LatLng(s.lat, s.lng), force = true)
        val pending = synchronized(recorded) { recorded.size >= 2 }
        _state.update { it.copy(recording = false, hasPendingRecording = pending) }
    }

    private fun realism(start: Long): MotionRealism.Session {
        val (level, pct) = realismParams()
        return MotionRealism.session(start, level, pct)
    }

    private fun traveledAt(now: Long): Double {
        val seconds = (now - routeStartMs).coerceAtLeast(0L) / 1000.0
        return routeOffset + realism(routeStartTs).distance(_state.value.preset.speedMs, seconds)
    }

    private fun ensureTicking() {
        lastTickTs = elapsed()
        if (!autoTick || tickJob?.isActive == true) return
        tickJob = scope.launch {
            while (isActive) {
                tick(elapsed())
                delay(TICK_MS)
            }
        }
    }

    @Synchronized
    internal fun tick(now: Long) {
        val dt = ((now - lastTickTs).coerceIn(0L, 1000L)) / 1000.0
        lastTickTs = now
        val s = _state.value
        when {
            s.mode == Mode.ROUTE -> {
                val routePath = path ?: return
                val pos = routePath.positionAt(traveledAt(now), stopAtDestination)
                _state.update { it.copy(lat = pos.lat, lng = pos.lng, bearing = pos.bearing) }
                if (pos.arrived && !arrived) {
                    arrived = true
                    routeOffset = routePath.totalDistance
                    routeStartMs = now
                    routeStartTs = clock()
                    requestRouteWrite()
                }
            }

            s.returning -> {
                val target = pausePoint ?: return
                val here = LatLng(s.lat, s.lng)
                val remaining = GeoMath.distance(here, target)
                val step = s.preset.speedMs * dt
                if (remaining <= maxOf(step, 1.0)) {
                    _state.update { it.copy(lat = target.lat, lng = target.lng) }
                    resumeRoute(now)
                } else {
                    val bearing = GeoMath.bearing(here, target)
                    moveBy(here, bearing, step, s.preset.speedMs, now)
                }
            }

            s.mode == Mode.MANUAL && joyIntensity > 0f -> {
                val speed = s.preset.speedMs * joyIntensity
                moveBy(LatLng(s.lat, s.lng), joyBearing.toFloat(), speed * dt, speed, now)
            }
        }
        if (_state.value.recording)
            appendRecordedPoint(LatLng(_state.value.lat, _state.value.lng), force = false)
    }

    private fun moveBy(from: LatLng, bearing: Float, meters: Double, speed: Double, now: Long) {
        val next = GeoMath.destination(from, bearing.toDouble(), meters)
        _state.update { it.copy(lat = next.lat, lng = next.lng, bearing = bearing) }
        val bearingChanged = angleDiff(bearing, lastWrittenBearing) >= 20f
        val speedChanged = abs(speed - lastWrittenSpeed) > maxOf(0.3 * lastWrittenSpeed, 0.2)
        val interval = now - lastWriteTs
        if (
            interval >= WRITE_INTERVAL_MS ||
                ((bearingChanged || speedChanged) && interval >= MIN_WRITE_INTERVAL_MS)
        ) {
            requestManualWrite(next.lat, next.lng, bearing, speed, now, continuous = true)
        }
    }

    private fun resumeRoute(now: Long) {
        val target = pausePoint ?: return
        routeOffset = pauseDistance
        routeStartMs = now
        routeStartTs = clock()
        pausePoint = null
        initialManual = false
        _state.update {
            it.copy(
                mode = Mode.ROUTE,
                paused = false,
                returning = false,
                lat = target.lat,
                lng = target.lng,
            )
        }
        requestRouteWrite()
    }

    private fun requestManualWrite(
        lat: Double,
        lng: Double,
        bearing: Float,
        speed: Double,
        now: Long,
        continuous: Boolean = false,
    ) {
        lastWriteTs = now
        lastWrittenBearing = bearing
        lastWrittenSpeed = speed
        val s = _state.value
        // The UI uses paused=true for both manual starts and explicitly paused routes.
        val phase =
            when {
                s.returning -> MotionPhase.RETURNING
                s.paused && !initialManual -> MotionPhase.PAUSED
                else -> MotionPhase.MANUAL
            }
        enqueueWrite(
            MotionUpdate(sessionId, phase, s.preset, lat, lng, bearing, speed, clock()),
            continuous,
        )
    }

    private fun requestRouteWrite() {
        val routePath = path ?: return
        val s = _state.value
        enqueueWrite(
            MotionUpdate(
                sessionId,
                if (arrived) MotionPhase.ARRIVED else MotionPhase.ROUTE,
                s.preset,
                s.lat,
                s.lng,
                s.bearing,
                s.preset.speedMs,
                routeStartTs,
                routePath,
                routeOffset,
                stopAtDestination,
            )
        )
    }

    private fun enqueueWrite(update: MotionUpdate, continuous: Boolean = false) {
        // Only supersede periodic positions. Pause/resume and input edges must stay ordered.
        val epoch = generation
        val sequence = ++latestWrite
        val isCurrent = { generation == epoch && (!continuous || sequence == latestWrite) }
        writes.trySend {
            if (isCurrent()) sink.writeMotion(update, isCurrent)
        }
    }

    private fun appendRecordedPoint(p: LatLng, force: Boolean) {
        synchronized(recorded) {
            val last = recorded.lastOrNull()
            if (last == null) {
                recorded += p
                return
            }
            val d = GeoMath.distance(last, p)
            val turned =
                recorded.size >= 2 &&
                    angleDiff(
                        GeoMath.bearing(recorded[recorded.size - 2], last),
                        GeoMath.bearing(last, p),
                    ) >= 25f
            if (!(d >= 5.0 || (d >= 2.0 && turned) || (force && d >= 0.5))) return
            recorded += p
            _state.update { it.copy(recordedDistanceM = it.recordedDistanceM + d) }
        }
    }

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    companion object {
        private const val TICK_MS = 100L
        private const val WRITE_INTERVAL_MS = 1000L
        private const val MIN_WRITE_INTERVAL_MS = 250L

        val PRESETS =
            listOf(
                SpeedPreset("WALKING", 1.4),
                SpeedPreset("RUNNING", 3.0),
                SpeedPreset("CYCLING", 5.5),
                SpeedPreset("DRIVING", 15.0),
            )
    }
}
