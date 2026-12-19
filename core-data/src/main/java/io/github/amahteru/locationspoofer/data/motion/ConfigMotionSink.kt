package io.github.amahteru.locationspoofer.data.motion

import io.github.amahteru.locationspoofer.data.model.RoutePoint
import io.github.amahteru.locationspoofer.data.repository.LocationRepository
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.ConfigManager

class ConfigMotionSink(
    private val locationRepository: LocationRepository,
    private val configManager: ConfigManager,
) : MotionController.MotionSink {
    override fun currentConfig(): SpoofConfig? = configManager.desiredConfig()

    override suspend fun writeMotion(
        update: MotionController.MotionUpdate,
        isCurrent: () -> Boolean,
    ) {
        configManager.patchConfig { current ->
            if (isCurrent()) update.applyTo(current) else null
        }
    }

    override suspend fun saveRoute(name: String, points: List<RoutePoint>) {
        locationRepository.insertSavedRoute(name, points)
    }
}

internal fun MotionController.MotionUpdate.applyTo(current: SpoofConfig): SpoofConfig? {
    if (!current.active || current.motionSessionId != sessionId) return null
    return current.copy(
        lat = lat,
        lng = lng,
        isRouteMode = route != null,
        routePoints = route?.points ?: current.routePoints,
        simMode = if (route != null) preset.name else SpoofConfig.SIM_MODE_JOYSTICK,
        motionPreset = preset.name,
        motionPhase = phase,
        simBearing = bearing.toDouble(),
        speedMs = speedMs,
        startTimestamp = timestamp,
        routeDistanceOffset = if (route != null) distanceOffset else current.routeDistanceOffset,
        stopAtDestination = if (route != null) stopAtDestination else current.stopAtDestination,
    )
}
