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
    // Access under writeMutex only. Preferences can already contain a later queued toggle.
    private var stepEnabled = settingsManager.stepSimulationEnabled

    suspend fun saveConfig(config: SpoofConfig): Boolean {
        val effectiveMs = SystemClock.elapsedRealtime()
        return motionWrites.submit {
            writeLocked(config.copy(enableStepSimulation = stepEnabled), effectiveMs)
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

    private fun patchMotionLocked(
        effectiveMs: Long,
        mutate: (SpoofConfig) -> SpoofConfig?,
    ): Boolean {
        val current = restoreLocked() ?: return false
        val next = mutate(current) ?: return false
        return writeLocked(next, effectiveMs)
    }

    internal fun enqueueMotion(effectiveMs: Long, mutate: (SpoofConfig) -> SpoofConfig?) {
        motionWrites.enqueue { patchMotionLocked(effectiveMs, mutate) }
    }

    internal suspend fun patchMotion(effectiveMs: Long, mutate: (SpoofConfig) -> SpoofConfig?) =
        motionWrites.submit { patchMotionLocked(effectiveMs, mutate) }

    fun setStepSimulationEnabled(enabled: Boolean) {
        val effectiveMs = SystemClock.elapsedRealtime()
        settingsManager.stepSimulationEnabled = enabled
        motionWrites.enqueue {
            val current = restoreLocked()
            stepEnabled = enabled
            if (current?.active != true || current.enableStepSimulation == enabled) false
            else writeLocked(current.copy(enableStepSimulation = enabled), effectiveMs)
        }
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
    private val motionWrites = MotionWriteQueue(scope, writeMutex) {
        Log.e("LocationSpoofer", "Motion config write failed", it)
        _writeFailures.tryEmit(Unit)
    }
    private val bootCount =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    @Volatile
    private var lastConfig: SpoofConfig? =
        transportPrefs.getString("desired_config", null)?.let {
            runCatching { Json.decodeFromString<SpoofConfig>(it) }.getOrNull()
        }
    @Volatile private var publicationPending = lastConfig != null
    @SuppressLint("UseKtx")
    private val localStore = ConfigSnapshotStore { snapshot ->
        transportPrefs.edit().putString("desired_config", snapshot).commit()
    }
    private var restored = lastConfig == null

    fun desiredConfig(): SpoofConfig? = lastConfig

    init {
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
                if (publicationPending || localStore.pending)
                    writeMutex.withLock {
                        localStore.retry()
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
        if (
            anchor == null || anchor.bootCount != bootCount ||
                anchor.lineage.isBlank() || anchor.publishedElapsedMs < anchor.elapsedMs ||
                anchor.publishedElapsedMs > SystemClock.elapsedRealtime() ||
                (joystick && current.speedMs != 0.0) || current.enableStepSimulation != stepEnabled
        ) {
            // No live joystick input survives an app process restart.
            return persistLocked(
                current.copy(
                    speedMs = if (joystick) 0.0 else current.speedMs,
                    enableStepSimulation = stepEnabled,
                )
            )
        }
        restored = true
        return current
    }

    private fun persistLocked(requested: SpoofConfig, effectiveMs: Long? = null): SpoofConfig {
        val config =
            StepEngine.transition(
                lastConfig,
                requested.copy(altitudeVariationM = settingsManager.altitudeVariationM.toDouble()),
                SystemClock.elapsedRealtime(),
                System.currentTimeMillis(),
                bootCount,
                effectiveMs,
            )
        // A local write failure must not prevent publishing a pause or stop.
        localStore.save(Json.encodeToString(config))
        if (localStore.pending) _writeFailures.tryEmit(Unit)
        restored = true
        lastConfig = config
        publicationPending = true
        if (config.active) addressRequests.trySend(config)
        return config
    }

    private fun writeLocked(requested: SpoofConfig, effectiveMs: Long? = null): Boolean {
        val config = persistLocked(requested, effectiveMs)
        val service = XposedModuleStatus.mService
        if (service == null) {
            Log.w("LocationSpoofer", "Framework disconnected; latest configuration queued")
            _writeFailures.tryEmit(Unit)
            return false
        }
        return publishLocked(config, service) && !localStore.pending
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

/** Called under the writer mutex. Retrying a snapshot must never run a transition twice. */
internal class ConfigSnapshotStore(private val commit: (String) -> Boolean) {
    @Volatile private var unsaved: String? = null
    val pending get() = unsaved != null

    fun save(snapshot: String) {
        val saved = try {
            commit(snapshot)
        } catch (_: Exception) {
            false
        }
        unsaved = if (saved) null else snapshot
    }

    fun retry() {
        unsaved?.let(::save)
    }
}
