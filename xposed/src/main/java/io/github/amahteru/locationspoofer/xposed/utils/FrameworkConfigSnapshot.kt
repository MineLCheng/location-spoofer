package io.github.amahteru.locationspoofer.xposed.utils

import io.github.amahteru.locationspoofer.model.ConfigEnvelope
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.FrameworkConfigChannel
import kotlinx.serialization.json.Json

internal data class FrameworkConfigSnapshot(
    val config: SpoofConfig,
    val source: String,
    val publishedAt: Long,
    val id: String,
) {
    // Preferences and the head file may arrive in either order. A retry gets a new
    // envelope id, but its already-settled motion checkpoint is unchanged.
    fun supersedes(current: FrameworkConfigSnapshot?, requireNewer: Boolean): Boolean {
        if (current == null) return true
        if (id == current.id) return false
        if (config.motionRevision > 0 || current.config.motionRevision > 0)
            return config.motionRevision > current.config.motionRevision
        return !requireNewer || publishedAt > current.publishedAt
    }

    companion object {
        fun decode(text: String, readFile: (String) -> String): FrameworkConfigSnapshot {
            val envelope = Json.decodeFromString<ConfigEnvelope>(text)
            require(envelope.version == FrameworkConfigChannel.VERSION) {
                "Unsupported config version"
            }
            require(envelope.id.isNotBlank()) { "Missing snapshot identity" }
            val file = envelope.file
            val payload =
                if (file == null) requireNotNull(envelope.payload) { "Missing config payload" }
                else {
                    require(FrameworkConfigChannel.isConfigFile(file)) {
                        "Invalid remote config filename"
                    }
                    readFile(file)
                }
            return FrameworkConfigSnapshot(
                Json.decodeFromString<SpoofConfig>(payload),
                if (file == null) "libxposed:remote-preferences" else "libxposed:remote-file",
                envelope.publishedAt,
                envelope.id,
            )
        }
    }
}
