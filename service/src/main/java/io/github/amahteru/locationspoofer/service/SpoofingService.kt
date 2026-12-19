package io.github.amahteru.locationspoofer.service

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.amahteru.locationspoofer.data.motion.MotionController
import io.github.amahteru.locationspoofer.data.repository.LocationRepository
import java.util.*
import kotlinx.coroutines.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class SpoofingService : Service(), KoinComponent {

    private val motionController: MotionController by inject()
    private val locationRepository: LocationRepository by inject()
    private val scope = MainScope()
    private var notificationJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val contentIntent by lazy { launchPendingIntent() }

    companion object {
        const val ACTION_START = "ACTION_START"
        const val EXTRA_LAT = "EXTRA_LAT"
        const val EXTRA_LNG = "EXTRA_LNG"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "SpoofingServiceChannel"
        private const val NOTIFICATION_UPDATE_MS = 2000L

        var isRunning = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        createServiceChannel(
            CHANNEL_ID,
            R.string.spoofing_service_channel_name,
            getString(R.string.spoofing_bg_notification_title),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when {
            intent == null -> restoreAfterRestart()
            intent.action == ACTION_START ->
                startSpoofing(
                    intent.getDoubleExtra(EXTRA_LAT, 0.0),
                    intent.getDoubleExtra(EXTRA_LNG, 0.0),
                )
        }
        return START_STICKY
    }

    private fun restoreAfterRestart() {
        val config = locationRepository.activeConfig() ?: return stopSelf()
        startSpoofing(config.lat, config.lng)
    }

    private fun startSpoofing(lat: Double, lng: Double) {
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(motionController.state.value.copy(lat = lat, lng = lng)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } catch (e: Throwable) {
            Log.w("LocationSpoofer", "startForeground refused, reverting spoofing", e)
            revertSpoofing()
            return
        }
        acquireWakeLock()
        isRunning = true

        // A sticky or boot restart can happen before the UI has migrated the saved anchor.
        scope.launch(Dispatchers.Default) {
            motionController.syncIfIdle(locationRepository.restoreActiveConfig())
        }

        notificationJob?.cancel()
        notificationJob = scope.launch {
            motionController.state.collect {
                if (it.active)
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(it))
                delay(NOTIFICATION_UPDATE_MS)
            }
        }
    }

    private fun revertSpoofing() {
        val appContext = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            motionController.onStopped()
            locationRepository.stopSpoofing(appContext)
        }
    }

    private fun buildNotification(state: MotionController.State): Notification {
        val title =
            when {
                state.hasRoute -> R.string.spoofing_notification_route
                state.mode == MotionController.Mode.MANUAL ->
                    R.string.spoofing_notification_joystick
                else -> R.string.spoofing_notification_point
            }
        return serviceNotification(CHANNEL_ID, contentIntent)
            .setContentTitle(getString(title))
            .setContentText(String.format(Locale.US, "%.6f, %.6f", state.lng, state.lat))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            wakeLock =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "LocationSpoofer:BackgroundSpoofingWakeLock",
                    )
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
        } catch (e: Throwable) {
            Log.w("LocationSpoofer", "Wake lock acquire failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {}
        wakeLock = null
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        isRunning = false
        releaseWakeLock()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
