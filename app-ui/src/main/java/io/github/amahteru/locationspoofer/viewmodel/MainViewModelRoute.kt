package io.github.amahteru.locationspoofer.viewmodel

import android.util.Log
import androidx.lifecycle.viewModelScope
import io.github.amahteru.locationspoofer.data.db.CollectionRouteRecord
import io.github.amahteru.locationspoofer.data.db.displayName
import io.github.amahteru.locationspoofer.data.model.*
import io.github.amahteru.locationspoofer.data.motion.MotionController
import io.github.amahteru.locationspoofer.data.repository.ActiveRoute
import io.github.amahteru.locationspoofer.model.MotionPhase
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.ui.R
import io.github.amahteru.locationspoofer.ui.components.AppSnackbar
import io.github.amahteru.locationspoofer.utils.CoordinateUtils
import io.github.amahteru.locationspoofer.utils.GeoMath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock

internal fun MainViewModel.addRoutePoint(lat: Double, lng: Double) {
    mutableUiState.update { it.copy(routePoints = it.routePoints + RoutePoint(lat, lng)) }
}

internal fun MainViewModel.undoLastRoutePoint() {
    mutableUiState.update { state ->
        if (state.routePoints.isEmpty()) state
        else state.copy(routePoints = state.routePoints.dropLast(1))
    }
}

internal fun MainViewModel.finishSelectingPoints() {
    if (mutableUiState.value.routePoints.size < 2) return
    mutableUiState.update { it.copy(routePlanStage = RoutePlanStage.READY) }
}

internal fun MainViewModel.restartSelectingPoints() {
    cancelRoutePlanning()
    mutableUiState.update {
        it.copy(
            routePoints = emptyList(),
            routePlanStage = RoutePlanStage.SELECTING,
            selectedCollectionRouteId = null,
        )
    }
}

internal fun MainViewModel.setRouteRunMode(mode: RouteRunMode) {
    mutableUiState.update { it.copy(routeRunMode = mode) }
}

internal fun MainViewModel.saveRoute(name: String, points: List<RoutePoint>) {
    viewModelScope.launch(Dispatchers.IO) {
        locationRepository.insertSavedRoute(name, points)
    }
    AppSnackbar.show(context.getString(R.string.favorite_added, name))
}

internal fun MainViewModel.toggleCollectedRouteFavorite(route: CollectionRouteRecord) {
    val points = route.routePoints()
    val existing = mutableUiState.value.savedRoutes.firstOrNull { it.points == points }
    if (existing != null) deleteSavedRoute(existing)
    else
        saveRoute(
            route.name.ifBlank { context.getString(R.string.collection_route_unnamed) },
            points,
        )
}

internal fun MainViewModel.deleteSavedRoute(route: SavedRoute) {
    viewModelScope.launch(Dispatchers.IO) {
        val entity = locationRepository.getSavedRoute(route.id) ?: return@launch
        locationRepository.deleteSavedRoute(route.id)
        AppSnackbar.show(
            context.getString(R.string.favorite_removed, route.name),
            actionLabel = context.getString(R.string.undo),
            onAction = {
                viewModelScope.launch(Dispatchers.IO) {
                    locationRepository.insertSavedRouteEntity(entity)
                }
            },
        )
    }
}

internal fun MainViewModel.renameSavedRoute(route: SavedRoute, name: String) {
    viewModelScope.launch(Dispatchers.IO) {
        locationRepository.renameSavedRoute(route.id, name)
    }
    AppSnackbar.show(context.getString(R.string.save_success))
}

internal fun MainViewModel.setRouteSimMode(mode: SimMode) {
    mutableUiState.update { it.copy(routeSimMode = mode) }
}

internal fun MainViewModel.setCustomSpeedMs(speed: Double) {
    mutableUiState.update { it.copy(customSpeedMs = speed.coerceIn(0.1, 100.0)) }
}

private fun MainViewModel.getEffectiveSpeedMs(): Double {
    val state = mutableUiState.value
    return if (state.routeSimMode == SimMode.CUSTOM) state.customSpeedMs
    else state.routeSimMode.speedMs
}

internal fun MainViewModel.joystickMaxSpeedMs(): Float =
    getEffectiveSpeedMs().takeIf { it > 0.0 }?.toFloat() ?: SimMode.WALKING.speedMs.toFloat()

internal fun MainViewModel.confirmMapPoint(lat: Double, lng: Double, isDragging: Boolean = false) {
    if (motionController.state.value.hasRoute) return
    val before = mutableUiState.value
    val currentLat = before.latitudeInput.toDoubleOrNull()
    val currentLng = before.longitudeInput.toDoubleOrNull()
    val unchanged =
        currentLat != null &&
            currentLng != null &&
            GeoMath.distance(
                CoordinateUtils.LatLng(currentLat, currentLng),
                CoordinateUtils.LatLng(lat, lng),
            ) < 1.0
    if (unchanged && (isDragging || !mapDragPending)) return
    mapDragPending = isDragging
    mutableUiState.update {
        it.copy(
            latitudeInput = CoordinateUtils.format(lat),
            longitudeInput = CoordinateUtils.format(lng),
            showCoordinateError = false,
        )
    }
    evaluateMockCapabilities()
    val state = mutableUiState.value
    if (state.isSpoofingActive) {
        val sessionId = locationRepository.activeConfig()?.motionSessionId ?: return
        viewModelScope.launch {
            val fetched =
                !isDragging && fetchMissingEnvironment(lat, lng, state.mockWifi, state.mockCell)
            evaluateMockCapabilitiesSuspend(
                state.latitudeInput.toDouble(),
                state.longitudeInput.toDouble(),
                fetched,
            )
            val updatedState = mutableUiState.value
            if (locationRepository.activeConfig()?.motionSessionId != sessionId) return@launch
            motionController.onStaticStarted(lat, lng)
            locationRepository.moveStatic(
                sessionId = sessionId,
                lat = lat,
                lng = lng,
                mockWifi = updatedState.simulatedWifi,
                mockCell = updatedState.simulatedCell,
                mockBluetooth = updatedState.simulatedBluetooth,
                enableJitter = updatedState.enableJitter,
                environment = updatedState.collectedEnvironment,
            )
        }
    }
}

internal fun MainViewModel.setUseRealRoute(use: Boolean) {
    mutableUiState.update { it.copy(useRealRoute = use) }
}

internal fun MainViewModel.setStopAtDestination(stop: Boolean) {
    mutableUiState.update { it.copy(stopAtDestination = stop) }
}

internal fun MainViewModel.startRoutePlanning() {
    val state = mutableUiState.value
    if (state.isFetchingRoute) return
    if (state.isContinuousScanning || state.isStoppingCollection) {
        AppSnackbar.show(context.getString(R.string.disable_continuous_scan_route_first))
        return
    }
    if (state.routePoints.size < 2) return
    if (state.routeRunMode == RouteRunMode.MANUAL && !ensureOverlayPermission()) return

    if (state.useRealRoute) {
        mutableUiState.update { it.copy(isFetchingRoute = true) }
        fetchRealRouteAndStart(state.routePoints)
    } else {
        startSimulationWithPoints(state.routePoints, realRoute = false)
    }
}

internal fun MainViewModel.cancelRoutePlanning() {
    routeFetchJob?.cancel()
    routeFetchJob = null
    if (mutableUiState.value.isFetchingRoute) {
        mutableUiState.update { it.copy(isFetchingRoute = false) }
    }
}

@Suppress("DEPRECATION")
private fun MainViewModel.fetchRealRouteAndStart(points: List<RoutePoint>) {
    routeFetchJob?.cancel()
    routeFetchJob =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                com.amap.api.services.core.ServiceSettings.updatePrivacyShow(context, true, true)
                com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(context, true)

                val routeSearch = com.amap.api.services.route.RouteSearch(context)
                val allRealPoints = mutableListOf<RoutePoint>()
                var hasError = false

                for (i in 0 until points.size - 1) {
                    ensureActive()
                    val start = com.amap.api.services.core.LatLonPoint(points[i].lat, points[i].lng)
                    val end =
                        com.amap.api.services.core.LatLonPoint(points[i + 1].lat, points[i + 1].lng)
                    val fromAndTo = com.amap.api.services.route.RouteSearch.FromAndTo(start, end)

                    val query =
                        com.amap.api.services.route.RouteSearch.DriveRouteQuery(
                            fromAndTo,
                            com.amap.api.services.route.RouteSearch.DrivingDefault,
                            null,
                            null,
                            "",
                        )

                    val result = routeSearch.calculateDriveRoute(query)
                    ensureActive()
                    if (result != null && result.paths.isNotEmpty()) {
                        val path = result.paths[0]
                        val segmentPoints = mutableListOf<RoutePoint>()
                        for (step in path.steps) {
                            for (polyline in step.polyline) {
                                segmentPoints.add(RoutePoint(polyline.latitude, polyline.longitude))
                            }
                        }
                        allRealPoints.addAll(segmentPoints)
                    } else {
                        hasError = true
                        break
                    }
                }

                ensureActive()
                if (!hasError && allRealPoints.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        mutableUiState.update { it.copy(isFetchingRoute = false) }
                        startSimulationWithPoints(allRealPoints, realRoute = true)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        mutableUiState.update { it.copy(isFetchingRoute = false) }
                        AppSnackbar.show(
                            context.getString(R.string.route_plan_failed_fallback_straight),
                            long = true,
                        )
                        startSimulationWithPoints(points, realRoute = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LocationSpoofer", "Route planning failed", e)
                withContext(Dispatchers.Main) {
                    mutableUiState.update { it.copy(isFetchingRoute = false) }
                    val msg =
                        when {
                            e !is com.amap.api.services.core.AMapException ->
                                context.getString(R.string.route_request_exception, e.message ?: "")
                            e.errorCode ==
                                com.amap.api.services.core.AMapException
                                    .CODE_AMAP_DAILY_QUERY_OVER_LIMIT ||
                                e.errorCode ==
                                    com.amap.api.services.core.AMapException
                                        .CODE_AMAP_IP_QUERY_OVER_LIMIT ->
                                context.getString(R.string.amap_quota_exhausted_fallback_format)
                            else ->
                                context.getString(
                                    R.string.amap_api_exception_format,
                                    e.errorCode,
                                    e.errorMessage ?: "",
                                )
                        }
                    AppSnackbar.show(msg, long = true)
                    startSimulationWithPoints(points, realRoute = false)
                }
            }
        }
}

private fun MainViewModel.startSimulationWithPoints(
    pointsToRun: List<RoutePoint>,
    realRoute: Boolean,
) {
    val startPoint = pointsToRun.first()

    mutableUiState.update {
        it.copy(
            latitudeInput = CoordinateUtils.format(startPoint.lat),
            longitudeInput = CoordinateUtils.format(startPoint.lng),
            routePlanStage = RoutePlanStage.RUNNING,
            routePoints = pointsToRun,
        )
    }

    val isLoop = mutableUiState.value.routeRunMode == RouteRunMode.LOOP
    val now = System.currentTimeMillis()
    val speed = getEffectiveSpeedMs()

    viewModelScope.launch {
        applyEnvironment(
            environmentRecordsAt(startPoint.lat, startPoint.lng),
            startPoint.lat,
            startPoint.lng,
        )
        val started =
            locationRepository.startSpoofing(
                context,
                mutableUiState.value.let { state ->
                    SpoofConfig(
                        lat = startPoint.lat,
                        lng = startPoint.lng,
                        simMode =
                            if (isLoop) state.routeSimMode.name else SpoofConfig.SIM_MODE_STILL,
                        motionPhase = if (isLoop) MotionPhase.ROUTE else MotionPhase.MANUAL,
                        motionPreset = state.routeSimMode.name,
                        speedMs = if (isLoop) speed else 0.0,
                        startTimestamp = now,
                        isRouteMode = isLoop,
                        routePoints = pointsToRun.map { CoordinateUtils.LatLng(it.lat, it.lng) },
                        stopAtDestination = state.stopAtDestination,
                        useRealRoute = realRoute,
                        environment = state.collectedEnvironment,
                        mockWifi = state.simulatedWifi,
                        mockCell = state.simulatedCell,
                        mockBluetooth = state.simulatedBluetooth,
                        enableJitter = state.enableJitter,
                    )
                },
            )
        if (!started) {
            showStartRefused()
            stopRoutePlanning(alreadyStopped = true)
            return@launch
        }
        val preset =
            MotionController.SpeedPreset(
                mutableUiState.value.routeSimMode.name,
                joystickMaxSpeedMs().toDouble(),
            )
        motionController.onRouteStarted(
            pointsToRun,
            preset,
            mutableUiState.value.stopAtDestination,
            now,
            startPaused = !isLoop,
        )
        if (!isLoop) locationRepository.setFloatingJoystickVisible(context, true)
        mutableUiState.update {
            it.copy(isSpoofingActive = true)
        }
    }
}

internal fun MainViewModel.restoreActiveRoute(route: ActiveRoute) {
    if (!motionController.state.value.hasRoute) {
        val preset = MotionController.SpeedPreset(route.simMode, route.speedMs)
        motionController.onRouteStarted(
            route.points,
            preset,
            route.stopAtDestination,
            route.startTimestamp,
            distanceOffset = route.distanceOffset,
        )
    }
    val simMode = SimMode.entries.firstOrNull { it.name == route.simMode }
    mutableUiState.update {
        it.copy(
            isSpoofingActive = true,
            routePlanStage = RoutePlanStage.RUNNING,
            routePoints = route.points,
            routeRunMode = RouteRunMode.LOOP,
            useRealRoute = route.useRealRoute,
            stopAtDestination = route.stopAtDestination,
            routeSimMode = simMode ?: it.routeSimMode,
            customSpeedMs = if (simMode == SimMode.CUSTOM) route.speedMs else it.customSpeedMs,
        )
    }
}

internal fun MainViewModel.stopRoutePlanning(alreadyStopped: Boolean = false) {
    cancelRoutePlanning()
    stopSpoofing(alreadyStopped)
    resetRouteState()
}

private fun MainViewModel.resetRouteState() {
    environmentUpdateJob?.cancel()
    mutableUiState.update {
        it.copy(
            routePlanStage = RoutePlanStage.IDLE,
            routePoints = emptyList(),
            routeRunMode = RouteRunMode.LOOP,
        )
    }
}

internal fun MainViewModel.pauseRoute() {
    motionController.pause()
}

internal fun MainViewModel.resumeRoute() {
    motionController.resume()
}

internal fun MainViewModel.holdRouteAtCurrentPosition() {
    switchRouteToStatic(RoutePlanStage.IDLE, keepStartPoint = false)
}

internal fun MainViewModel.replanRouteFromCurrentPosition() {
    switchRouteToStatic(RoutePlanStage.SELECTING, keepStartPoint = true)
}

private fun MainViewModel.switchRouteToStatic(nextStage: RoutePlanStage, keepStartPoint: Boolean) {
    val sessionId = locationRepository.activeConfig()?.motionSessionId ?: return
    val lat = mutableUiState.value.latitudeInput.toDoubleOrNull() ?: return
    val lng = mutableUiState.value.longitudeInput.toDoubleOrNull() ?: return
    motionController.onStaticStarted(lat, lng)
    mutableUiState.update {
        it.copy(
            routePlanStage = nextStage,
            routePoints = if (keepStartPoint) listOf(RoutePoint(lat, lng)) else emptyList(),
            routeRunMode = RouteRunMode.LOOP,
            selectedCollectionRouteId = null,
        )
    }
    viewModelScope.launch {
        val state = mutableUiState.value
        locationRepository.moveStatic(
            sessionId = sessionId,
            lat = lat,
            lng = lng,
            mockWifi = state.simulatedWifi,
            mockCell = state.simulatedCell,
            mockBluetooth = state.simulatedBluetooth,
            enableJitter = state.enableJitter,
        )
    }
}

internal fun MainViewModel.saveCurrentLocation(name: String) {
    val lng = mutableUiState.value.longitudeInput.toDoubleOrNull() ?: return
    val lat = mutableUiState.value.latitudeInput.toDoubleOrNull() ?: return
    settingsRepository.addSavedLocation(SavedLocation(name, lat, lng))
    mutableUiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
    AppSnackbar.show(context.getString(R.string.favorite_added, name))
}

internal fun MainViewModel.toggleCollectedLocationFavorite(locationId: Long) {
    viewModelScope.launch {
        favoriteToggleMutex.withLock {
            val record =
                withContext(Dispatchers.IO) {
                    environmentDao.getCompleteLocationById(locationId)
                }
            if (record == null) {
                AppSnackbar.show(context.getString(R.string.favorite_failed), long = true)
                return@withLock
            }

            val lat = record.location.lat
            val lng = record.location.lng
            val existing = settingsRepository.getSavedLocations().firstOrNull { it.isAt(lat, lng) }
            if (existing != null) {
                removeSavedLocation(existing)
            } else {
                val name = record.location.displayName()
                settingsRepository.addSavedLocation(SavedLocation(name, lat, lng))
                mutableUiState.update {
                    it.copy(savedLocations = settingsRepository.getSavedLocations())
                }
                AppSnackbar.show(context.getString(R.string.favorite_added, name))
            }
        }
    }
}

internal fun MainViewModel.syncFavoriteCoordinateIfExists(
    oldLat: Double,
    oldLng: Double,
    newLat: Double,
    newLng: Double,
) {
    settingsRepository.setSavedLocations(
        settingsRepository
            .getSavedLocations()
            .map { if (it.isAt(oldLat, oldLng)) it.copy(lat = newLat, lng = newLng) else it }
            .distinctBy { it.lat to it.lng }
    )
    mutableUiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

internal fun MainViewModel.loadSavedLocation(loc: SavedLocation) {
    mutableUiState.update {
        it.copy(
            latitudeInput = CoordinateUtils.format(loc.lat),
            longitudeInput = CoordinateUtils.format(loc.lng),
        )
    }
    evaluateMockCapabilities()
}

internal fun MainViewModel.removeSavedLocation(location: SavedLocation) {
    val index =
        settingsRepository.getSavedLocations().indexOfFirst { it.isAt(location.lat, location.lng) }
    settingsRepository.removeSavedLocation(location)
    mutableUiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
    AppSnackbar.show(
        context.getString(R.string.favorite_removed, location.name),
        actionLabel = context.getString(R.string.undo),
        onAction = {
            val saved = settingsRepository.getSavedLocations().toMutableList()
            if (saved.none { it.isAt(location.lat, location.lng) }) {
                saved.add(index.coerceIn(0, saved.size), location)
                settingsRepository.setSavedLocations(saved)
                mutableUiState.update { it.copy(savedLocations = saved) }
            }
        },
    )
}

internal fun MainViewModel.renameSavedLocation(location: SavedLocation, name: String) {
    settingsRepository.setSavedLocations(
        settingsRepository.getSavedLocations().map {
            if (it == location) it.copy(name = name) else it
        }
    )
    mutableUiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
    AppSnackbar.show(context.getString(R.string.save_success))
}

internal fun MainViewModel.loadSavedRoute(route: SavedRoute) {
    mutableUiState.update {
        it.copy(
            routePoints = route.points,
            routePlanStage = RoutePlanStage.READY,
        )
    }
}

internal fun MainViewModel.observeMotionController() {
    viewModelScope.launch {
        var hadRoute = false
        var lastStaticPosition: Pair<Double, Double>? = null
        var wasActive: Boolean? = null
        motionController.state.collect { st ->
            if (wasActive != null && st.active != wasActive) {
                if (mutableUiState.value.isFetchingRoute) cancelRoutePlanning()
                if (st.active != mutableUiState.value.isSpoofingActive)
                    mutableUiState.update { it.copy(isSpoofingActive = st.active) }
            }
            wasActive = st.active
            val routeEnded = hadRoute && !st.hasRoute
            hadRoute = st.hasRoute
            if (routeEnded && mutableUiState.value.routePlanStage == RoutePlanStage.RUNNING) {
                resetRouteState()
            }
            if (st.paused != mutableUiState.value.isRoutePaused) {
                mutableUiState.update { it.copy(isRoutePaused = st.paused) }
            }
            val staticPosition =
                if (st.mode == MotionController.Mode.STATIC) st.lat to st.lng else null
            if (staticPosition != null && staticPosition != lastStaticPosition)
                syncStaticPosition(st.lat, st.lng)
            lastStaticPosition = staticPosition
            if (!st.active) return@collect
            if (st.mode == MotionController.Mode.ROUTE || st.mode == MotionController.Mode.MANUAL) {
                updatePosition(st.lat, st.lng)
            }
            val simMode = SimMode.entries.firstOrNull { it.name == st.preset.name }
            if (simMode != null && simMode != mutableUiState.value.routeSimMode) {
                mutableUiState.update { it.copy(routeSimMode = simMode) }
            }
        }
    }
}

private fun MainViewModel.syncStaticPosition(lat: Double, lng: Double) {
    val state = mutableUiState.value
    val currentLat = state.latitudeInput.toDoubleOrNull()
    val currentLng = state.longitudeInput.toDoubleOrNull()
    if (
        currentLat != null &&
            currentLng != null &&
            GeoMath.distance(
                CoordinateUtils.LatLng(currentLat, currentLng),
                CoordinateUtils.LatLng(lat, lng),
            ) < 1.0
    )
        return
    if (state.isFetchingRoute) cancelRoutePlanning()
    mutableUiState.update {
        it.copy(
            latitudeInput = CoordinateUtils.format(lat),
            longitudeInput = CoordinateUtils.format(lng),
            showCoordinateError = false,
        )
    }
    evaluateMockCapabilities()
}

private fun MainViewModel.updatePosition(lat: Double, lng: Double) {
    mutableUiState.update {
        it.copy(
            latitudeInput = CoordinateUtils.format(lat),
            longitudeInput = CoordinateUtils.format(lng),
            showCoordinateError = false,
        )
    }

    val distance =
        GeoMath.distance(
            CoordinateUtils.LatLng(lastDbQueryLat, lastDbQueryLng),
            CoordinateUtils.LatLng(lat, lng),
        )

    val coveredRouteId =
        CollectionRouteMatcher.routeAt(
                collectionRoutes.value,
                CoordinateUtils.LatLng(lat, lng),
                mutableUiState.value.selectedCollectionRouteId,
            )
            ?.route
            ?.id
    if (distance > 20.0 || coveredRouteId != lastEnvironmentRouteId) {
        lastEnvironmentRouteId = coveredRouteId
        lastDbQueryLat = lat
        lastDbQueryLng = lng

        environmentUpdateJob?.cancel()
        environmentUpdateJob = viewModelScope.launch {
            applyEnvironment(environmentRecordsAt(lat, lng), lat, lng)
            val state = mutableUiState.value
            locationRepository.updateEnvironment(
                state.collectedEnvironment,
                state.simulatedWifi,
                state.simulatedCell,
                state.simulatedBluetooth,
            )
        }
    }
}
