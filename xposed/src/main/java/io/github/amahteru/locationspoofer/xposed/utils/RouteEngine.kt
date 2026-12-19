package io.github.amahteru.locationspoofer.xposed.utils

import android.os.SystemClock
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.AltitudeModel
import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.GeoMath
import io.github.amahteru.locationspoofer.utils.MotionRealism
import io.github.amahteru.locationspoofer.utils.RoutePath
import io.github.amahteru.locationspoofer.utils.StepGate

data class SpoofedMotion(
    val lat: Double,
    val lng: Double,
    val bearing: Float,
    val speed: Float,
)

object RouteEngine {
    private fun elapsed(config: SpoofConfig, wallMs: Long): Long {
        val anchor = config.stepAnchor
        return if (anchor != null && SystemClock.elapsedRealtime() >= anchor.elapsedMs)
            SystemClock.elapsedRealtime() - anchor.motionStartMs
        else (wallMs - config.startTimestamp).coerceAtLeast(0L)
    }

    @Volatile private var cachedPath: RoutePath? = null

    private fun routePath(routePoints: List<LatLng>): RoutePath =
        cachedPath?.takeIf { it.points === routePoints }
            ?: RoutePath(routePoints).also { cachedPath = it }

    private fun extrapolateJoystick(
        config: SpoofConfig,
        now: Long,
        base: LatLng,
        bearing: Float,
    ): SpoofedMotion {
        val speed = config.speedMs
        val startTime = config.startTimestamp
        if (speed <= 0.0 || startTime <= 0L) return SpoofedMotion(base.lat, base.lng, bearing, 0f)

        val age = elapsed(config, now)
        val elapsedSec = age.coerceAtMost(StepGate.JOYSTICK_TIMEOUT_MS) / 1000.0
        val pos = GeoMath.destination(base, bearing.toDouble(), speed * elapsedSec)
        val current = if (age >= StepGate.JOYSTICK_TIMEOUT_MS) 0f else speed.toFloat()
        return SpoofedMotion(pos.lat, pos.lng, bearing, current)
    }

    fun calculateCurrentPosition(
        config: SpoofConfig,
        now: Long = System.currentTimeMillis(),
    ): SpoofedMotion {
        val base = LatLng(config.lat, config.lng)
        val baseBearing = config.simBearing.toFloat()
        val routeArray = config.routePoints

        if (!config.isRouteMode || routeArray.size < 2) {
            if (config.simMode == SpoofConfig.SIM_MODE_JOYSTICK) {
                return extrapolateJoystick(config, now, base, baseBearing)
            }
            return SpoofedMotion(base.lat, base.lng, baseBearing, 0f)
        }

        val path = routePath(routeArray)
        if (!path.isValid) return SpoofedMotion(base.lat, base.lng, baseBearing, 0f)

        val speed = config.speedMs.coerceAtLeast(0.0)
        val rawStartTime = config.startTimestamp
        val startTime = if (rawStartTime > 0L) rawStartTime else now
        val elapsedSec = if (rawStartTime > 0L) elapsed(config, now) / 1000.0 else 0.0
        val realism = realismSession(config, startTime)
        val offset = config.routeDistanceOffset.coerceAtLeast(0.0)
        val traveled = offset + realism.distance(speed, elapsedSec)

        val pos = path.positionAt(traveled, config.stopAtDestination)
        val currentSpeed = if (pos.arrived) 0f else realism.speed(speed, elapsedSec).toFloat()
        return SpoofedMotion(pos.lat, pos.lng, pos.bearing, currentSpeed)
    }

    fun realisticAltitude(config: SpoofConfig, now: Long = System.currentTimeMillis()): Double {
        val base = config.altitude
        val drift = MotionRealism.Level.fromId(config.realismLevel).altitudeAmplitudeM
        val variation = config.altitudeVariationM
        if (variation <= 0.0) return base
        val pos = calculateCurrentPosition(config, now)
        return AltitudeModel.altitude(base, variation, drift, pos.lat, pos.lng, now)
    }

    fun realismSession(
        config: SpoofConfig,
        startTimestamp: Long = config.startTimestamp,
    ): MotionRealism.Session =
        MotionRealism.session(
            startTimestamp,
            config.realismLevel,
            config.speedFluctuationPct,
        )
}
