package io.github.amahteru.locationspoofer.model

import io.github.amahteru.locationspoofer.utils.CoordinateUtils.LatLng
import io.github.amahteru.locationspoofer.utils.MotionRealism
import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
enum class MotionPhase {
    UNKNOWN, STATIC, ROUTE, MANUAL, PAUSED, RETURNING, ARRIVED
}

/** An immutable checkpoint in the device's elapsedRealtime clock, shared across processes. */
@Serializable
data class StepAnchor(
    val elapsedMs: Long,
    val total: Double,
    val bootCount: Int,
    val epoch: Long,
    val motionStartMs: Long,
    val lastStepMs: Long = elapsedMs,
    // Consecutive settled crossings ending at floor(total), oldest first.
    val recentStepTimesMs: List<Long> = emptyList(),
    val lineage: String = "",
    val publishedElapsedMs: Long = elapsedMs,
)

@Serializable
data class SpoofConfig(
    val active: Boolean = false,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val address: SpoofAddress = SpoofAddress(),
    val simMode: String = SIM_MODE_STILL,
    val simBearing: Double = 0.0,
    val speedMs: Double = 0.0,
    val startTimestamp: Long = 0L,
    val isRouteMode: Boolean = false,
    val routePoints: List<LatLng> = emptyList(),
    val routeDistanceOffset: Double = 0.0,
    val stopAtDestination: Boolean = false,
    val useRealRoute: Boolean = false,
    val environment: SignalEnvironment = SignalEnvironment(),
    val mockWifi: Boolean = true,
    val mockCell: Boolean = true,
    val mockBluetooth: Boolean = true,
    val enableJitter: Boolean = true,
    val altitude: Double = 0.0,
    val altitudeVariationM: Double = 0.0,
    val satelliteCount: Int = 20,
    val realismLevel: Int = MotionRealism.Level.OFF.id,
    val speedFluctuationPct: Int = 0,
    val enableStepSimulation: Boolean = true,
    val motionPreset: String = "",
    val motionPhase: MotionPhase = MotionPhase.UNKNOWN,
    val motionSessionId: String = "",
    val motionRevision: Long = 0L,
    val stepAnchor: StepAnchor? = null,
    val motionPresetSpeedMs: Double = 0.0,
) {
    companion object {
        const val SIM_MODE_STILL = "STILL"
        const val SIM_MODE_JOYSTICK = "JOYSTICK"
    }
}

@Serializable
data class SpoofAddress(
    val province: String = "",
    val city: String = "",
    val district: String = "",
    val street: String = "",
    val streetNum: String = "",
    val text: String = "",
    val country: String = "",
    val poiName: String = "",
)

@Serializable
data class SignalEnvironment(
    val wifi: WifiEnvironment = WifiEnvironment(),
    val cells: List<CellTower> = emptyList(),
    val bluetooth: List<BluetoothBeacon> = emptyList(),
)

@Serializable
data class WifiEnvironment(
    val isConnected: Boolean = false,
    val connected: WifiAccessPoint? = null,
    val nearby: List<WifiAccessPoint> = emptyList(),
)

@Serializable
data class WifiAccessPoint(
    val bssid: String,
    val ssid: String = "",
    val vendor: String = "",
    val level: Int = -65,
    val frequency: Int = 2412,
    val channel: Int = 0,
    val capabilities: String = "",
    val macAddress: String = "",
    val linkSpeed: Int = 65,
    val networkId: Int = 1,
    val wifiStandard: Int = 6,
)

@Serializable
data class CellTower(
    val type: String = "LTE",
    val mcc: Int = 460,
    val mnc: Int = 0,
    val tac: Int = 0,
    val lac: Int = 0,
    val ci: Int = 0,
    val cid: Int = 0,
    val pci: Int = 0,
    val psc: Int = 0,
    val nci: Long = 0L,
    val networkId: Int = 0,
    val systemId: Int = 0,
    val basestationId: Int = 0,
    val dbm: Int = -80,
    val isRegistered: Boolean = false,
) {
    companion object {
        fun normalizeType(raw: String): String =
            when (raw.uppercase(Locale.US)) {
                "GSM" -> "GSM"
                "UMTS",
                "WCDMA" -> "WCDMA"
                "NR",
                "NR5G",
                "5G" -> "NR"
                "CDMA" -> "CDMA"
                else -> "LTE"
            }
    }
}

@Serializable
data class BluetoothBeacon(
    val address: String,
    val name: String = "",
    val rssi: Int = -60,
    val scanRecordHex: String = "",
    val isConnected: Boolean = false,
)

@Serializable
data class ConfigEnvelope(
    val version: Int,
    val id: String,
    val publishedAt: Long,
    val payload: String? = null,
    val file: String? = null,
)
