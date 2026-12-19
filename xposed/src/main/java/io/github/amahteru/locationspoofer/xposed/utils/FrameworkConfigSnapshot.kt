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
        val next = config.stepAnchor
        val old = current.config.stepAnchor
        // An app data reset starts the revision sequence over. Order independent
        // sequences by when their checkpoints were written, not when a retry was sent.
        if (next != null && old != null && next.lineage != old.lineage) {
            if (next.lineage.isBlank()) return false
            if (next.bootCount >= 0 && old.bootCount >= 0 && next.bootCount != old.bootCount)
                return next.bootCount > old.bootCount
            if (next.publishedElapsedMs != old.publishedElapsedMs)
                return next.publishedElapsedMs > old.publishedElapsedMs
            // Millisecond tie during migration: prefer the versioned checkpoint.
            return old.lineage.isBlank() || (!config.active && current.config.active)
        }
        if (next == null && old != null) return false
        if (config.motionRevision > 0 || current.config.motionRevision > 0)
            return config.motionRevision > current.config.motionRevision
        return !requireNewer || publishedAt > current.publishedAt
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String, readFile: (String) -> String): FrameworkConfigSnapshot {
            val envelope = json.decodeFromString<ConfigEnvelope>(text)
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
                json.decodeFromString<SpoofConfig>(payload),
                if (file == null) "libxposed:remote-preferences" else "libxposed:remote-file",
                envelope.publishedAt,
                envelope.id,
            )
        }
    }
}
