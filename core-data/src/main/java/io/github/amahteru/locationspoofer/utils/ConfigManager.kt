package io.github.amahteru.locationspoofer.utils

import android.annotation.SuppressLint
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.amahteru.locationspoofer.model.SpoofAddress
import io.github.amahteru.locationspoofer.model.SpoofConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

private const val GEOCODE_RETRY_MS = 30_000L

class ConfigManager(
    private val context: Context,
    private val settingsManager: SettingsManager,
) {
    private var lastGeocodedLat = -999.0
    private var lastGeocodedLng = -999.0
    private var cachedAddress = SpoofAddress()
    private var lastGeocodeFailureMs = 0L

    suspend fun saveConfig(config: SpoofConfig): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                writeLocked(config.copy(enableStepSimulation = settingsManager.stepSimulationEnabled))
            }
        }

    private val _writeFailures =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val writeFailures: SharedFlow<Unit> = _writeFailures

    suspend fun patchConfig(mutate: (SpoofConfig) -> SpoofConfig?): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val base = restoreLocked() ?: return@withLock false
                val next = mutate(base) ?: return@withLock false
                writeLocked(next)
            }
        }

    fun setStepSimulationEnabled(enabled: Boolean) {
        settingsManager.stepSimulationEnabled = enabled
        stepToggles.trySend(lastConfig?.motionSessionId to enabled)
    }

    suspend fun restoreSession() {
        withContext(Dispatchers.IO) { writeMutex.withLock { restoreLocked() } }
    }

    fun realismParams(): Pair<Int, Int> =
        lastConfig?.takeIf { it.active }?.let { it.realismLevel to it.speedFluctuationPct }
            ?: (settingsManager.realismLevel to settingsManager.speedFluctuationPct)

    private fun geocodeBlocking(
        geocoder: Geocoder,
        lat: Double,
        lng: Double,
    ): List<Address>? {
        val latch = CountDownLatch(1)
        var result: List<Address>? = null
        geocoder.getFromLocation(
            lat,
            lng,
            1,
            object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: MutableList<Address>) {
                    result = addresses
                    latch.countDown()
                }

                override fun onError(errorMessage: String?) {
                    latch.countDown()
                }
            },
        )
        latch.await(5, TimeUnit.SECONDS)
        return result
    }

    private fun refreshGeocodeIfMoved(lat: Double, lng: Double) {
        val dist = FloatArray(1)
        if (lastGeocodedLat != -999.0) {
            Location.distanceBetween(lastGeocodedLat, lastGeocodedLng, lat, lng, dist)
        }
        if (lastGeocodedLat != -999.0 && dist[0] <= 500f) return
        val now = SystemClock.elapsedRealtime()
        if (lastGeocodeFailureMs != 0L && now - lastGeocodeFailureMs < GEOCODE_RETRY_MS) return
        val addr =
            try {
                val wgs = CoordinateUtils.gcj02ToWgs84(lat, lng)
                geocodeBlocking(Geocoder(context), wgs.lat, wgs.lng)?.firstOrNull()
            } catch (e: Exception) {
                null
            }
        if (addr == null) {
            lastGeocodeFailureMs = now
            setCachedAddress(null)
            return
        }
        lastGeocodeFailureMs = 0L
        lastGeocodedLat = lat
        lastGeocodedLng = lng
        setCachedAddress(addr)
    }

    private fun setCachedAddress(addr: Address?) {
        cachedAddress =
            if (addr == null) SpoofAddress()
            else
                SpoofAddress(
                    province = addr.adminArea ?: "",
                    city = addr.locality ?: addr.subAdminArea ?: "",
                    district = addr.subLocality ?: "",
                    street = addr.thoroughfare ?: "",
                    streetNum = addr.subThoroughfare ?: "",
                    text = addr.getAddressLine(0) ?: "",
                    country = addr.countryName ?: "",
                    poiName = addr.featureName ?: "",
                )
    }

    private val writeMutex = Mutex()

    private val transportPrefs =
        context.getSharedPreferences("framework_config_state", Context.MODE_PRIVATE)
    private val publisher = FrameworkConfigPublisher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val addressRequests = Channel<SpoofConfig>(Channel.CONFLATED)
    private val stepToggles = Channel<Pair<String?, Boolean>>(Channel.UNLIMITED)
    private val bootCount =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    @Volatile
    private var lastConfig: SpoofConfig? =
        transportPrefs.getString("desired_config", null)?.let {
            runCatching { Json.decodeFromString<SpoofConfig>(it) }.getOrNull()
        }
    @Volatile private var publicationPending = lastConfig != null
    private var restored = lastConfig == null

    fun desiredConfig(): SpoofConfig? = lastConfig

    init {
        // Each edge changes the step epoch. Reading only the latest preference loses off/on pairs.
        scope.launch {
            for ((session, enabled) in stepToggles) {
                writeMutex.withLock {
                    val current = restoreLocked()?.takeIf { it.active } ?: return@withLock
                    val value =
                        if (session == current.motionSessionId) enabled
                        else settingsManager.stepSimulationEnabled
                    if (current.enableStepSimulation != value) {
                        writeLocked(current.copy(enableStepSimulation = value))
                    }
                }
            }
        }
        // Reverse geocoding can block for seconds. Never put it on the motion write path.
        scope.launch {
            for (snapshot in addressRequests) {
                refreshGeocodeIfMoved(snapshot.lat, snapshot.lng)
                if (cachedAddress == snapshot.address) continue
                writeMutex.withLock {
                    if (lastConfig === snapshot) writeLocked(snapshot.copy(address = cachedAddress))
                }
            }
        }
        scope.launch {
            XposedModuleStatus.service.collect { service ->
                if (service != null)
                    writeMutex.withLock {
                        publisher.onReconnect()
                        restoreLocked()?.let { publishLocked(it, service) }
                    }
            }
        }
        scope.launch {
            while (isActive) {
                delay(3_000)
                if (publicationPending)
                    writeMutex.withLock {
                        val service = XposedModuleStatus.mService
                        if (publicationPending && service != null)
                            restoreLocked()?.let {
                                publishLocked(it, service, notifyFailure = false)
                            }
                    }
            }
        }
    }

    // Migrate once, before either transport can publish persisted data from a previous boot.
    private fun restoreLocked(): SpoofConfig? {
        val current = lastConfig ?: return null
        if (restored) return current
        val anchor = current.stepAnchor
        val joystick = current.active && current.simMode == SpoofConfig.SIM_MODE_JOYSTICK
        val enabled = settingsManager.stepSimulationEnabled
        if (
            anchor == null || anchor.bootCount != bootCount ||
                anchor.elapsedMs > SystemClock.elapsedRealtime() ||
                (joystick && current.speedMs != 0.0) || current.enableStepSimulation != enabled
        ) {
            // No live joystick input survives an app process restart.
            return persistLocked(
                current.copy(
                    speedMs = if (joystick) 0.0 else current.speedMs,
                    enableStepSimulation = enabled,
                )
            )
        }
        restored = true
        return current
    }

    @SuppressLint("UseKtx")
    private fun persistLocked(requested: SpoofConfig): SpoofConfig? {
        val config =
            StepEngine.transition(
                lastConfig,
                requested.copy(altitudeVariationM = settingsManager.altitudeVariationM.toDouble()),
                SystemClock.elapsedRealtime(),
                System.currentTimeMillis(),
                bootCount,
            )
        if (
            !transportPrefs.edit().putString("desired_config", Json.encodeToString(config)).commit()
        ) {
            _writeFailures.tryEmit(Unit)
            return null
        }
        restored = true
        lastConfig = config
        publicationPending = true
        if (config.active) addressRequests.trySend(config)
        return config
    }

    private fun writeLocked(requested: SpoofConfig): Boolean {
        val config = persistLocked(requested) ?: return false
        val service = XposedModuleStatus.mService
        if (service == null) {
            Log.w("LocationSpoofer", "Framework disconnected; latest configuration queued")
            _writeFailures.tryEmit(Unit)
            return false
        }
        return publishLocked(config, service)
    }

    private fun publishLocked(
        config: SpoofConfig,
        service: io.github.libxposed.service.XposedService,
        notifyFailure: Boolean = true,
    ): Boolean {
        return try {
            val prefs = service.getRemotePreferences(FrameworkConfigChannel.GROUP)
            publisher.publish(
                Json.encodeToString(config),
                object : FrameworkConfigStore {
                    @SuppressLint("UseKtx")
                    override fun commit(snapshot: String): Boolean =
                        prefs
                            .edit()
                            .putString(FrameworkConfigChannel.SNAPSHOT_KEY, snapshot)
                            .commit()

                    override fun writeFile(name: String, payload: ByteArray) {
                        ParcelFileDescriptor.AutoCloseOutputStream(service.openRemoteFile(name))
                            .use { it.write(payload) }
                    }

                    override fun writeHead(snapshot: String) {
                        ParcelFileDescriptor.AutoCloseOutputStream(
                                service.openRemoteFile(FrameworkConfigChannel.HEAD_FILE)
                            )
                            .use {
                                it.channel.truncate(0)
                                it.write(snapshot.toByteArray(Charsets.UTF_8))
                            }
                    }

                    override fun listFiles(): List<String> = service.listRemoteFiles().toList()

                    override fun deleteFile(name: String) {
                        service.deleteRemoteFile(name)
                    }
                },
            )
            publicationPending = false
            true
        } catch (error: Exception) {
            Log.e("LocationSpoofer", "Framework config publication failed", error)
            publicationPending = true
            if (notifyFailure) _writeFailures.tryEmit(Unit)
            false
        }
    }
}
