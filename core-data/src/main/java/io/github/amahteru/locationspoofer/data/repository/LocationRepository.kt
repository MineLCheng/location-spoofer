package io.github.amahteru.locationspoofer.data.repository

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.amahteru.locationspoofer.data.db.SavedRouteDao
import io.github.amahteru.locationspoofer.data.db.SavedRouteEntity
import io.github.amahteru.locationspoofer.data.model.RootSetupTestResult
import io.github.amahteru.locationspoofer.data.model.RoutePoint
import io.github.amahteru.locationspoofer.data.motion.savedPreset
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SignalEnvironment
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.ConfigManager
import io.github.amahteru.locationspoofer.utils.RootManager
import io.github.amahteru.locationspoofer.utils.SettingsManager
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

data class ActiveRoute(
    val points: List<RoutePoint>,
    val simMode: String,
    val speedMs: Double,
    val startTimestamp: Long,
    val distanceOffset: Double,
    val stopAtDestination: Boolean,
    val useRealRoute: Boolean,
    val manualStart: Boolean,
)

internal fun SpoofConfig.toActiveRoute(): ActiveRoute? {
    if (!active || routePoints.size < 2) return null
    if (!isRouteMode && motionPhase != MotionPhase.MANUAL &&
        motionPhase != MotionPhase.PAUSED && motionPhase != MotionPhase.RETURNING
    ) return null
    val preset = savedPreset()
    return ActiveRoute(
        points = routePoints.map { RoutePoint(it.lat, it.lng) },
        simMode = if (isRouteMode) simMode else preset.name,
        speedMs = if (isRouteMode) speedMs else preset.speedMs,
        startTimestamp = startTimestamp,
        distanceOffset = routeDistanceOffset,
        stopAtDestination = stopAtDestination,
        useRealRoute = useRealRoute,
        manualStart = motionPhase == MotionPhase.MANUAL,
    )
}

class LocationRepository(
    private val configManager: ConfigManager,
    private val rootManager: RootManager,
    private val settingsManager: SettingsManager,
    private val savedRouteDao: SavedRouteDao,
    private val spoofingServiceController: SpoofingServiceController,
) {
    suspend fun checkRootAccess(): Boolean = rootManager.checkRootAccess()

    suspend fun testRootSetup(): RootSetupTestResult = rootManager.testRootSetup()

    suspend fun forceStopApps(packages: List<String>) = rootManager.forceStopApps(packages)

    suspend fun recoverAfterBoot(context: Context): Boolean {
        configManager.restoreSession()
        val hasRoot = rootManager.checkRootAccess()

        val active = activeConfig()
        if (active != null) {
            spoofingServiceController.startForeground(context, active.lat, active.lng)
        } else if (spoofingServiceController.isRunning) {
            stopSpoofing(context)
        }

        return hasRoot
    }

    fun activeConfig(): SpoofConfig? = configManager.desiredConfig()?.takeIf { it.active }

    suspend fun restoreActiveConfig(): SpoofConfig? {
        configManager.restoreSession()
        return activeConfig()
    }

    suspend fun startSpoofing(context: Context, config: SpoofConfig): Boolean {
        rootManager.clearMockLocationApp()
        val phase =
            when {
                config.motionPhase != MotionPhase.UNKNOWN -> config.motionPhase
                config.isRouteMode -> MotionPhase.ROUTE
                else -> MotionPhase.STATIC
            }
        save(
            config.copy(motionPhase = phase),
            settingsManager.realismLevel to settingsManager.speedFluctuationPct,
        )

        return try {
            spoofingServiceController.startForeground(context, config.lat, config.lng)
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w("LocationSpoofer", "Start from background refused, reverting spoofing", e)
            stopSpoofing(context)
            false
        }
    }

    fun activeRoute(): ActiveRoute? = activeConfig()?.toActiveRoute()

    suspend fun stopSpoofing(context: Context) {
        configManager.saveConfig(SpoofConfig())

        spoofingServiceController.stop(context)
        rootManager.clearMockLocationApp()
    }

    fun startCollectionService(context: Context) =
        spoofingServiceController.startCollection(context)

    fun stopCollectionService(context: Context) = spoofingServiceController.stopCollection(context)

    fun setFloatingJoystickVisible(context: Context, visible: Boolean) =
        spoofingServiceController.setFloatingJoystickVisible(context, visible)

    fun setStepSimulationEnabled(enabled: Boolean) = configManager.setStepSimulationEnabled(enabled)

    suspend fun patchConfig(mutate: (SpoofConfig) -> SpoofConfig): Boolean =
        configManager.patchConfig(mutate)

    val configWriteFailures
        get() = configManager.writeFailures

    suspend fun updateEnvironment(
        environment: SignalEnvironment,
        mockWifi: Boolean,
        mockCell: Boolean,
        mockBluetooth: Boolean,
    ) {
        configManager.patchConfig {
            it.copy(
                environment = environment,
                mockWifi = mockWifi,
                mockCell = mockCell,
                mockBluetooth = mockBluetooth,
            )
        }
    }

    suspend fun moveStatic(
        sessionId: String,
        lat: Double,
        lng: Double,
        mockWifi: Boolean,
        mockCell: Boolean,
        mockBluetooth: Boolean,
        enableJitter: Boolean,
        environment: SignalEnvironment? = null,
    ) {
        configManager.patchMotion(SystemClock.elapsedRealtime()) { session ->
            if (!session.active || session.motionSessionId != sessionId) return@patchMotion null
            session.copy(
                lat = lat,
                lng = lng,
                motionPhase = MotionPhase.STATIC,
                motionPreset = "",
                motionPresetSpeedMs = 0.0,
                simMode = SpoofConfig.SIM_MODE_STILL,
                simBearing = 0.0,
                speedMs = 0.0,
                isRouteMode = false,
                routePoints = emptyList(),
                routeDistanceOffset = 0.0,
                stopAtDestination = false,
                useRealRoute = false,
                environment = environment ?: session.environment,
                mockWifi = mockWifi,
                mockCell = mockCell,
                mockBluetooth = mockBluetooth,
                enableJitter = enableJitter,
            )
        }
    }

    private suspend fun save(config: SpoofConfig, realism: Pair<Int, Int>) =
        configManager.saveConfig(
            config.copy(
                active = true,
                altitude = settingsManager.altitude.toDoubleOrNull() ?: 0.0,
                satelliteCount = settingsManager.satelliteCount.toIntOrNull() ?: 20,
                realismLevel = realism.first,
                speedFluctuationPct = realism.second,
            )
        )

    fun getSavedRoutes(): Flow<List<SavedRouteEntity>> {
        return savedRouteDao.getAllSavedRoutes()
    }

    suspend fun getAllSavedRoutesList(): List<SavedRouteEntity> {
        return savedRouteDao.getAllSavedRoutesList()
    }

    suspend fun insertSavedRoute(name: String, points: List<RoutePoint>) {
        val pointsJson = Json.encodeToString(points)
        savedRouteDao.insertSavedRoute(
            SavedRouteEntity(
                name = name,
                pointsJson = pointsJson,
            )
        )
    }

    suspend fun insertSavedRouteEntity(route: SavedRouteEntity) {
        savedRouteDao.insertSavedRoute(route)
    }

    suspend fun getSavedRoute(id: Long): SavedRouteEntity? = savedRouteDao.getSavedRoute(id)

    suspend fun renameSavedRoute(id: Long, name: String) {
        savedRouteDao.renameSavedRoute(id, name)
    }

    suspend fun deleteSavedRoute(id: Long) {
        savedRouteDao.deleteSavedRoute(id)
    }
}
