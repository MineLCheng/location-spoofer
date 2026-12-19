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

    override fun enqueueMotion(
        update: MotionController.MotionUpdate,
        isCurrent: () -> Boolean,
    ) {
        configManager.enqueueMotion(update.effectiveMs) { current ->
            if (isCurrent()) update.applyTo(current) else null
        }
    }

    override suspend fun saveRoute(name: String, points: List<RoutePoint>) {
        locationRepository.insertSavedRoute(name, points)
    }
}

internal fun SpoofConfig.savedPreset(): MotionController.SpeedPreset {
    val name = motionPreset.ifBlank { simMode }
    val speed =
        motionPresetSpeedMs.takeIf { it > 0.0 && it.isFinite() }
            ?: MotionController.PRESETS.firstOrNull { it.name == name }?.speedMs
            ?: 0.0
    return MotionController.SpeedPreset(name, speed)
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
        motionPresetSpeedMs = preset.speedMs,
        motionPhase = phase,
        simBearing = bearing.toDouble(),
        speedMs = speedMs,
        startTimestamp = timestamp,
        routeDistanceOffset = distanceOffset,
        stopAtDestination = if (route != null) stopAtDestination else current.stopAtDestination,
    )
}
