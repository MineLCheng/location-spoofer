package io.github.amahteru.locationspoofer.xposed

import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.FrameworkConfigChannel
import io.github.amahteru.locationspoofer.xposed.hooks.*
import io.github.amahteru.locationspoofer.xposed.hooks.network.*
import io.github.amahteru.locationspoofer.xposed.utils.*
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.File
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LocationHooker : XposedModule() {
    init {
        XposedHelpers.module = this
    }

    internal val nmeaListenerProxies = ConcurrentHashMap<Any, Any>()
    internal val bleScanTimers = ConcurrentHashMap<Any, Timer>()
    internal val hookedCallbackClasses = ConcurrentHashMap<Class<*>, Boolean>()

    @Volatile internal var environmentHooksInstalled = false

    internal val capturedLocationListeners = CopyOnWriteArrayList<Any>()
    internal val capturedAMapListeners = CopyOnWriteArrayList<Any>()
    internal val capturedBaiduListeners = CopyOnWriteArrayList<Any>()
    internal val capturedTencentListeners = CopyOnWriteArrayList<Any>()
    internal val capturedFusedLocationCallbacks = CopyOnWriteArrayList<Any>()

    @Volatile internal var currentPackageName: String = ""

    @Volatile internal var currentClassLoader: ClassLoader? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        startFrameworkConfigReceiver()
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {}

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg = param.packageName
        val classLoader = param.classLoader
        handleLoadPackage(pkg, classLoader)
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        val loader = currentClassLoader ?: return false
        if (currentPackageName.isBlank()) return false
        val worker =
            synchronized(pollingLock) {
                val previous = configWorker
                configWorker = null
                isConfigWorkerStarted = false
                previous?.interrupt()
                previous
            }
        worker?.join(2_000)
        if (worker?.isAlive == true) {
            startConfigWorker()
            return false
        }
        configReceiver?.close()
        configReceiver = null
        param.setSavedInstanceState(
            hashMapOf<String, Any>(
                "host" to HotReloadHost(currentPackageName, loader).save(),
                "bootCount" to bootCount,
                "callbacks" to
                    arrayOf(
                        capturedLocationListeners.toTypedArray(),
                        capturedAMapListeners.toTypedArray(),
                        capturedBaiduListeners.toTypedArray(),
                        capturedTencentListeners.toTypedArray(),
                        capturedFusedLocationCallbacks.toTypedArray(),
                        bleScanTimers.keys.toTypedArray(),
                    ),
                "sensor" to SensorStepHooker.saveReloadState(),
            )
        )
        lastConfig = null
        nmeaListenerProxies.clear()
        bleScanTimers.values.forEach { it.cancel() }
        bleScanTimers.clear()
        capturedLocationListeners.clear()
        capturedAMapListeners.clear()
        capturedBaiduListeners.clear()
        capturedTencentListeners.clear()
        capturedFusedLocationCallbacks.clear()
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        val state = param.savedInstanceState as? Map<*, *>
        reinstallAfterHotReload(
            state = state?.get("host"),
            removeOldHooks = {
                bootCount = state?.get("bootCount") as? Int ?: -1
                startFrameworkConfigReceiver()
                val oldHooks = param.oldHookHandles
                val replaced = SensorStepHooker.transferHooks(state?.get("sensor"), oldHooks)
                oldHooks.filterNot { it in replaced }.forEach { it.unhook() }
            },
            install = { host ->
                currentPackageName = host.packageName
                currentClassLoader = host.classLoader
                handleLoadPackage(host.packageName, host.classLoader, deferWorker = true)
                val callbacks = state?.get("callbacks") as? Array<*>
                val lists =
                    listOf(
                        capturedLocationListeners,
                        capturedAMapListeners,
                        capturedBaiduListeners,
                        capturedTencentListeners,
                        capturedFusedLocationCallbacks,
                    )
                lists.forEachIndexed { index, list ->
                    (callbacks?.getOrNull(index) as? Array<*>)?.filterNotNull()?.let {
                        list.addAll(it)
                    }
                }
                startConfigWorker()
                (callbacks?.getOrNull(5) as? Array<*>)?.filterNotNull()?.forEach { callback ->
                    if (
                        hasTypeByName(
                            callback.javaClass,
                            "android.bluetooth.BluetoothAdapter\$LeScanCallback",
                        )
                    ) {
                        startOldLeScanTimer(callback, host.classLoader)
                    } else startBleTimer(callback, host.classLoader)
                }
                XposedBridge.log("[HotReload] Reinstalled hooks in ${param.processName}")
            },
        )
    }

    companion object {
        internal const val VERBOSE_CELL_BUILD_LOGS = false
        private const val LOCATION_PUSH_INTERVAL_MS = 1_000L

        internal fun primitiveDefault(type: Class<*>): Any? =
            when (type) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                java.lang.Double.TYPE -> 0.0
                java.lang.Short.TYPE -> 0.toShort()
                java.lang.Byte.TYPE -> 0.toByte()
                java.lang.Character.TYPE -> '\u0000'
                else -> null
            }

        fun hasTypeByName(clazz: Class<*>?, typeName: String): Boolean {
            if (clazz == null) return false
            if (clazz.name == typeName) return true
            for (iface in clazz.interfaces) {
                if (hasTypeByName(iface, typeName)) return true
            }
            return hasTypeByName(clazz.superclass, typeName)
        }
    }

    fun handleLoadPackage(pkg: String, classLoader: ClassLoader, deferWorker: Boolean = false) {
        val processName =
            try {
                File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
            } catch (e: Exception) {
                pkg
            }
        val actualHostPkg = processName.substringBefore(":")
        if (
            actualHostPkg.isNotBlank() &&
                !actualHostPkg.startsWith("android") &&
                actualHostPkg != "system_server" &&
                actualHostPkg != "system"
        ) {
            currentPackageName = actualHostPkg
        } else if (currentPackageName.isEmpty()) {
            currentPackageName = pkg
        }
        if (currentClassLoader == null || (pkg == currentPackageName)) {
            currentClassLoader = classLoader
        }

        if (!deferWorker) startConfigWorker()
        if (isSystemProcess(pkg, processName)) return

        if (environmentHooksInstalled) {
            readConfig()
            return
        }
        environmentHooksInstalled = true

        XposedBridge.log("[LocationSpoofer] Hooking package: $pkg process=$processName")
        XposedBridge.logOpenCellId("handleLoadPackage pkg=$pkg classLoader=$classLoader")

        hookAntiDetection(classLoader)

        hookLocationAPIs(classLoader, pkg)
        hookGnssStatus(classLoader)

        try {
            XposedHelpers.hookMethod(
                "android.app.Application",
                classLoader,
                "attachBaseContext",
                Context::class.java,
            ) { chain, method ->
                val result = chain.proceed(chain.args.toTypedArray())
                val app = chain.thisObject as? Application
                if (app != null) checkBoot(app)
                val appCl = app?.classLoader
                XposedBridge.log(
                    "[LocationSpoofer] attachBaseContext fired, appClassLoader=$appCl sameAsInitial=${appCl === classLoader}"
                )
                if (appCl != null) {
                    hookAllMapSdks(appCl)
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        try {
            XposedHelpers.hookMethod(
                "android.app.Application",
                classLoader,
                "onCreate",
            ) { chain, method ->
                val result = chain.proceed(chain.args.toTypedArray())
                val app = chain.thisObject as? Application
                if (app != null) checkBoot(app)
                val appCl = app?.classLoader
                XposedBridge.log(
                    "[LocationSpoofer] Application.onCreate fired, appClassLoader=$appCl sameAsInitial=${appCl === classLoader}"
                )
                if (appCl != null) {
                    hookAllMapSdks(appCl)
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        hookWifiEnvironment(classLoader)
        hookCellEnvironment(classLoader)
        hookConnectivityLayer(classLoader)
        hookBluetoothLE(classLoader)
        SensorStepHooker.hookSensorStepSimulation(classLoader)

        readConfig()
    }

    internal fun hookAllMapSdks(cl: ClassLoader) {
        runCatching { hookAMapSDK(cl) }
        runCatching { hookTencentSDK(cl) }
        runCatching { hookBaiduSDK(cl) }
        try {
            hookGoogleFusedLocation(cl)
        } catch (_: Throwable) {}
    }

    private fun isSystemProcess(pkg: String, processName: String): Boolean =
        pkg == "android" ||
            pkg == "system" ||
            processName == "system_server" ||
            processName == "system" ||
            pkg == "com.android.systemui" ||
            processName == "com.android.systemui" ||
            pkg == "com.android.phone" ||
            processName == "com.android.phone" ||
            pkg == "com.android.bluetooth" ||
            processName.startsWith("com.android.bluetooth")

    internal val rng = Random()
    internal var hookDriftLat = 0.0
    internal var hookDriftLng = 0.0
    internal var hookAccuracyDrift = 0.0
    internal var hookLastCallTime = 0L

    @Volatile internal var lastConfig: SpoofConfig? = null

    @Volatile internal var lastOpenCellConfigLogKey: String? = null

    @Volatile private var configReceiver: FrameworkConfigReceiver? = null
    @Volatile private var configWorker: Thread? = null
    @Volatile private var isConfigWorkerStarted = false
    private val pollingLock = Any()
    private val configLock = ReentrantLock()
    private val configChanged = configLock.newCondition()
    private var configVersion = 0L
    internal val mainHandler by lazy { runCatching { Handler(Looper.getMainLooper()) }.getOrNull() }

    @Volatile private var bootCount = -1

    private fun checkBoot(app: Application) {
        val boot = runCatching {
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        if (boot >= 0) synchronized(this) {
            bootCount = boot
            val old = lastConfig ?: return
            if (old.stepAnchor != null && staleBoot(old)) applyConfig(old)
        }
    }

    private fun staleBoot(config: SpoofConfig): Boolean {
        val anchor = config.stepAnchor ?: return false
        return anchor.elapsedMs > SystemClock.elapsedRealtime() ||
            (bootCount >= 0 && anchor.bootCount >= 0 && bootCount != anchor.bootCount)
    }

    @Synchronized
    private fun applyConfig(incoming: SpoofConfig) {
        // Do not replay a previous boot's checkpoint while waiting for the publisher.
        val config = if (staleBoot(incoming)) incoming.copy(stepAnchor = null) else incoming
        lastConfig = config
        SensorStepHooker.onConfigChanged(config)
        wakeMotionWorker()
    }

    internal fun wakeMotionWorker() {
        configLock.withLock {
            configVersion++
            configChanged.signalAll()
        }
    }

    private fun startFrameworkConfigReceiver() {
        if (configReceiver != null) return
        configReceiver =
            FrameworkConfigReceiver(
                    getPreferences = { getRemotePreferences(FrameworkConfigChannel.GROUP) },
                    readFile = { name ->
                        ParcelFileDescriptor.AutoCloseInputStream(openRemoteFile(name))
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readText() }
                    },
                    onConfig = { snapshot ->
                        val config = snapshot.config
                        applyConfig(config)
                        logOpenCellConfigLoaded(snapshot.source, config)
                    },
                    onError = { error ->
                        XposedBridge.log(
                            "[Config] Framework receive failed: ${error.javaClass.simpleName}: ${error.message}"
                        )
                    },
                    readHead = {
                        runCatching {
                            ParcelFileDescriptor.AutoCloseInputStream(
                                    openRemoteFile(FrameworkConfigChannel.HEAD_FILE)
                                )
                                .bufferedReader(Charsets.UTF_8)
                                .use { it.readText() }
                        }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                    },
                )
                .also { it.start() }
    }

    internal fun logOpenCellConfigLoaded(source: String, config: SpoofConfig) {
        val cellCount = config.environment.cells.size
        val btCount = config.environment.bluetooth.size
        val active = config.active
        val mockBt = config.mockBluetooth
        val lat = config.lat
        val lng = config.lng
        val logKey = "$active|$mockBt|$lat|$lng|$cellCount|$btCount"
        if (logKey != lastOpenCellConfigLogKey) {
            lastOpenCellConfigLogKey = logKey
            val msg =
                "[LocationSpoofer] 配置已加载[$source]: active=$active, pkg=$currentPackageName, lat=$lat, lng=$lng, 蓝牙数=$btCount, 基站数=$cellCount"
            XposedBridge.log(msg)
        }
    }

    internal fun readConfig(): SpoofConfig? = lastConfig

    private fun startConfigWorker() {
        if (!isConfigWorkerStarted) {
            synchronized(pollingLock) {
                if (!isConfigWorkerStarted) {
                    isConfigWorkerStarted = true

                    val worker = Thread {
                        val workerThread = Thread.currentThread()
                        var nextLocationPushAt = 0L
                        while (configWorker === workerThread && !workerThread.isInterrupted) {
                            try {
                                val seenVersion = configLock.withLock { configVersion }
                                val config = readConfig()
                                if (config == null || !config.active) {
                                    nextLocationPushAt = 0L
                                    awaitConfigChange(seenVersion, 0L)
                                    continue
                                }

                                val now = SystemClock.elapsedRealtime()
                                val stepDelay = SensorStepHooker.dispatchStepEvents(config)
                                if (config !== lastConfig) continue
                                if (now >= nextLocationPushAt) {
                                    pushSpoofedLocation(config, workerThread)
                                    nextLocationPushAt = now + LOCATION_PUSH_INTERVAL_MS
                                }

                                val delay = minOf(stepDelay, nextLocationPushAt - now) -
                                    (SystemClock.elapsedRealtime() - now)
                                awaitConfigChange(seenVersion, delay.coerceAtLeast(1L))
                            } catch (_: InterruptedException) {
                                break
                            } catch (t: Throwable) {
                                XposedBridge.log(
                                    "ConfigWorker error: " +
                                        t.javaClass.simpleName +
                                        ": " +
                                        t.message
                                )
                                if (!workerThread.isInterrupted) {
                                    try {
                                        Thread.sleep(250L)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                }
                            }
                        }
                    }
                        .apply {
                            isDaemon = true
                            name = "LocationSpoofer_MotionWorker"
                        }
                    configWorker = worker
                    worker.start()
                }
            }
        }
    }

    private fun awaitConfigChange(seenVersion: Long, timeoutMs: Long) {
        configLock.withLock {
            if (configVersion != seenVersion) return
            if (timeoutMs == 0L) configChanged.await()
            else configChanged.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun pushSpoofedLocation(newConfig: SpoofConfig, workerThread: Thread) {
        val timeNow = System.currentTimeMillis()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos()
        val motion = RouteEngine.calculateCurrentPosition(newConfig, timeNow)

        val basePkg = currentPackageName.substringBefore(":")
        if (basePkg == "io.github.amahteru.locationspoofer") return

        val cl = currentClassLoader
        val nCount = capturedLocationListeners.size
        val aCount = capturedAMapListeners.size
        val bCount = capturedBaiduListeners.size
        val tCount = capturedTencentListeners.size
        val fCount = capturedFusedLocationCallbacks.size

        val isStationary = motion.speed <= 0.05
        val (targetLat, targetLng) = getAppTargetCoordinate(motion.lat, motion.lng, "WGS-84")
        fun jittered(lat: Double, lng: Double) =
            if (isStationary) lat to lng else getJitteredLocation(lat, lng)
        val (pushLat, pushLng) = jittered(targetLat, targetLng)
        val pushSpeed = motion.speed
        val pushBearing = motion.bearing
        val pushAccuracy = if (isStationary) 2.5f else getJitteredAccuracy()
        val pushAltitude = RouteEngine.realisticAltitude(newConfig)

        val dispatchBlock = Runnable {
            if (configWorker !== workerThread) return@Runnable
            if (nCount > 0 && cl != null) {
                val listenersToNotify = capturedLocationListeners.toList()
                for (listener in listenersToNotify) {
                    try {
                        val mockLoc = Location(LocationManager.GPS_PROVIDER)
                        applySpoofedFix(
                            mockLoc,
                            pushLat,
                            pushLng,
                            pushSpeed,
                            pushBearing,
                            pushAccuracy,
                            newConfig,
                            timeNow,
                            elapsedNanos,
                        )
                        var called = false
                        try {
                            XposedHelpers.callMethod(
                                listener,
                                "onLocationChanged",
                                mockLoc,
                            )
                            called = true
                        } catch (_: Throwable) {}
                        if (!called) {
                            try {
                                XposedHelpers.callMethod(
                                    listener,
                                    "accept",
                                    mockLoc,
                                )
                                called = true
                            } catch (_: Throwable) {}
                        }
                        if (!called) {
                            try {
                                XposedHelpers.callMethod(
                                    listener,
                                    "onLocationChanged",
                                    listOf(mockLoc),
                                )
                                called = true
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                }
            }

            if (fCount > 0 && cl != null) {
                val callbacksToNotify = capturedFusedLocationCallbacks.toList()
                for (callback in callbacksToNotify) {
                    try {
                        val callbackCl = callback.javaClass.classLoader ?: cl
                        val mockLoc = Location(LocationManager.GPS_PROVIDER)
                        applySpoofedFix(
                            mockLoc,
                            pushLat,
                            pushLng,
                            pushSpeed,
                            pushBearing,
                            pushAccuracy,
                            newConfig,
                            timeNow,
                            elapsedNanos,
                        )

                        val locationResultClass =
                            Class.forName(
                                "com.google.android.gms.location.LocationResult",
                                false,
                                callbackCl,
                            )
                        val locationsList = Collections.singletonList(mockLoc)
                        val result =
                            XposedHelpers.callStaticMethod(
                                locationResultClass,
                                "create",
                                locationsList,
                            )
                        XposedHelpers.callMethod(callback, "onLocationResult", result)
                    } catch (_: Throwable) {}
                }
            }

            if (aCount > 0 && cl != null) {
                val (aMapLat, aMapLng) = getAppTargetCoordinate(motion.lat, motion.lng, "GCJ-02")
                val (aMapPushLat, aMapPushLng) = jittered(aMapLat, aMapLng)
                val listenersToNotify = capturedAMapListeners.toList()
                for (listener in listenersToNotify) {
                    try {
                        val listenerCl = listener.javaClass.classLoader ?: cl
                        val amapLocationClass =
                            Class.forName(
                                "com.amap.api.location.AMapLocation",
                                false,
                                listenerCl,
                            )
                        val mockAMapLoc =
                            amapLocationClass.getConstructor(String::class.java).newInstance("gps")
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setLatitude",
                            aMapPushLat,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setLongitude",
                            aMapPushLng,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setAccuracy",
                            pushAccuracy,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setSpeed",
                            pushSpeed,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setBearing",
                            pushBearing,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setAltitude",
                            pushAltitude,
                        )
                        XposedHelpers.callMethod(
                            mockAMapLoc,
                            "setTime",
                            timeNow,
                        )
                        try {
                            XposedHelpers.callMethod(
                                mockAMapLoc,
                                "setSatellites",
                                newConfig.satelliteCount,
                            )
                            XposedHelpers.callMethod(mockAMapLoc, "setGpsAccuracyStatus", 1)
                            XposedHelpers.callMethod(mockAMapLoc, "setLocationType", 1)
                        } catch (_: Throwable) {}
                        try {
                            val extras =
                                Bundle().also { putSatelliteExtras(it, newConfig.satelliteCount) }
                            XposedHelpers.callMethod(mockAMapLoc, "setExtras", extras)
                        } catch (_: Throwable) {}
                        try {
                            XposedHelpers.callMethod(
                                mockAMapLoc,
                                "setElapsedRealtimeNanos",
                                elapsedNanos,
                            )
                        } catch (_: Throwable) {}
                        try {
                            XposedHelpers.callMethod(
                                mockAMapLoc,
                                "setIsFromMockProvider",
                                false,
                            )
                        } catch (_: Throwable) {}
                        XposedHelpers.callMethod(
                            listener,
                            "onLocationChanged",
                            mockAMapLoc,
                        )
                    } catch (_: Throwable) {}
                }
            }

            if (bCount > 0 && cl != null) {
                val (baiduLat, baiduLng) = getAppTargetCoordinate(motion.lat, motion.lng, "BD-09")
                val (baiduPushLat, baiduPushLng) = jittered(baiduLat, baiduLng)
                val listenersToNotify = capturedBaiduListeners.toList()
                for (listener in listenersToNotify) {
                    try {
                        val listenerCl = listener.javaClass.classLoader ?: cl
                        val bdLocationClass =
                            Class.forName(
                                "com.baidu.location.BDLocation",
                                false,
                                listenerCl,
                            )
                        val mockBDLoc = bdLocationClass.getConstructor().newInstance()
                        XposedHelpers.callMethod(
                            mockBDLoc,
                            "setLatitude",
                            baiduPushLat,
                        )
                        XposedHelpers.callMethod(
                            mockBDLoc,
                            "setLongitude",
                            baiduPushLng,
                        )
                        runCatching {
                            XposedHelpers.setDoubleField(mockBDLoc, "mLatitude", baiduPushLat)
                        }
                        runCatching {
                            XposedHelpers.setDoubleField(mockBDLoc, "mLongitude", baiduPushLng)
                        }
                        runCatching { XposedHelpers.callMethod(mockBDLoc, "setCoorType", "bd09ll") }
                        runCatching {
                            XposedHelpers.setObjectField(mockBDLoc, "mCoorType", "bd09ll")
                        }
                        XposedHelpers.callMethod(mockBDLoc, "setRadius", pushAccuracy)
                        XposedHelpers.callMethod(mockBDLoc, "setSpeed", pushSpeed * 3.6f)
                        XposedHelpers.callMethod(mockBDLoc, "setDirection", pushBearing)
                        XposedHelpers.callMethod(mockBDLoc, "setLocType", 61)
                        XposedHelpers.callMethod(
                            mockBDLoc,
                            "setSatelliteNumber",
                            newConfig.satelliteCount,
                        )
                        XposedHelpers.callMethod(mockBDLoc, "setGpsCheckStatus", 1)
                        runCatching { XposedHelpers.callMethod(mockBDLoc, "setMockGps", 0) }
                        try {
                            XposedHelpers.callMethod(
                                mockBDLoc,
                                "setTime",
                                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
                            )
                        } catch (_: Throwable) {}
                        XposedHelpers.callMethod(
                            listener,
                            "onReceiveLocation",
                            mockBDLoc,
                        )
                    } catch (_: Throwable) {}
                }
            }

            if (tCount > 0 && cl != null) {
                try {
                    val (tencentLat, tencentLng) =
                        getAppTargetCoordinate(motion.lat, motion.lng, "GCJ-02")
                    val (tencentPushLat, tencentPushLng) = jittered(tencentLat, tencentLng)
                    val tencentLocInterface =
                        Class.forName(
                            "com.tencent.map.geolocation.TencentLocation",
                            false,
                            cl,
                        )
                    val proxyLoc =
                        Proxy.newProxyInstance(
                            cl,
                            arrayOf(tencentLocInterface),
                        ) { proxy, method, args ->
                            when (method.name) {
                                "getLatitude" -> tencentPushLat
                                "getLongitude" -> tencentPushLng
                                "getAltitude" -> pushAltitude
                                "getProvider" -> "gps"
                                "getAccuracy" -> pushAccuracy
                                "getSpeed" -> pushSpeed
                                "getBearing" -> pushBearing
                                "getTime" -> timeNow
                                "hashCode" -> System.identityHashCode(proxy)
                                "equals" -> proxy === args?.getOrNull(0)
                                "toString" -> "TencentLocation($tencentPushLat,$tencentPushLng)"
                                else -> primitiveDefault(method.returnType)
                            }
                        }
                    val listenersToNotify = capturedTencentListeners.toList()
                    for (listener in listenersToNotify) {
                        try {
                            XposedHelpers.callMethod(
                                listener,
                                "onLocationChanged",
                                proxyLoc,
                                0,
                                "ok",
                            )
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
        }

        val handler = mainHandler
        if (handler != null) handler.post(dispatchBlock) else dispatchBlock.run()
    }
}
