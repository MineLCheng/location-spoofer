package io.github.amahteru.locationspoofer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.amahteru.locationspoofer.data.db.EnvironmentDao
import io.github.amahteru.locationspoofer.data.model.EnvironmentResolver
import io.github.amahteru.locationspoofer.data.motion.MotionController
import io.github.amahteru.locationspoofer.data.repository.LocationRepository
import io.github.amahteru.locationspoofer.data.repository.SettingsRepository
import io.github.amahteru.locationspoofer.model.SpoofConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class SpoofingControlReceiver : BroadcastReceiver(), KoinComponent {
    private val locationRepository: LocationRepository by inject()
    private val settingsRepository: SettingsRepository by inject()
    private val motionController: MotionController by inject()
    private val environmentDao: EnvironmentDao by inject()

    companion object {
        const val ACTION_START = "io.github.amahteru.locationspoofer.START"
        const val ACTION_STOP = "io.github.amahteru.locationspoofer.STOP"
        const val EXTRA_FAVORITE = "favorite"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_START -> handleStart(context, intent)
                    ACTION_STOP -> handleStop(context)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleStart(context: Context, intent: Intent) {
        if (CollectionService.isRunning) return
        val index = intent.getIntExtra(EXTRA_FAVORITE, -1)
        val loc = settingsRepository.getSavedLocations().getOrNull(index) ?: return

        val records =
            EnvironmentResolver.recordsAt(
                environmentDao.getAllCompleteLocations(),
                environmentDao.getCollectionRoutes(),
                loc.lat,
                loc.lng,
            )
        val started =
            locationRepository.startSpoofing(
                context,
                SpoofConfig(
                    lat = loc.lat,
                    lng = loc.lng,
                    startTimestamp = System.currentTimeMillis(),
                    environment = EnvironmentResolver.resolve(records, loc.lat, loc.lng),
                    mockWifi = settingsRepository.mockWifi && EnvironmentResolver.hasWifi(records),
                    mockCell = settingsRepository.mockCell && EnvironmentResolver.hasCell(records),
                    mockBluetooth =
                        settingsRepository.mockBluetooth &&
                            EnvironmentResolver.hasBluetooth(records),
                    enableJitter = settingsRepository.enableJitter,
                ),
            )
        if (started) motionController.onStaticStarted(loc.lat, loc.lng)
        else motionController.onStopped()
    }

    private suspend fun handleStop(context: Context) {
        motionController.onStopped()
        locationRepository.stopSpoofing(context)
    }
}
