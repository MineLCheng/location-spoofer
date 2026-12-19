package io.github.amahteru.locationspoofer.xposed.utils

import io.github.amahteru.locationspoofer.model.ConfigEnvelope
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.FrameworkConfigChannel
import io.github.amahteru.locationspoofer.utils.StepEngine
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FrameworkConfigSnapshotTest {
    @Test fun reconnectedPublisherAndOutOfOrderTransports() {
        val first = StepEngine.transition(null, SpoofConfig(active = true), 10, 100, 1)
        val stopped = StepEngine.transition(first, SpoofConfig(), 20, 110, 1)
        val inline = ConfigEnvelope(
            FrameworkConfigChannel.VERSION, "prefs", 100L, payload = Json.encodeToString(first)
        )
        val head = ConfigEnvelope(
            FrameworkConfigChannel.VERSION, "head", 50L, file = "locationspoofer-config-test.json"
        )
        val old = FrameworkConfigSnapshot.decode(Json.encodeToString(inline)) { error("inline") }
        val latest = FrameworkConfigSnapshot.decode(Json.encodeToString(head)) { Json.encodeToString(stopped) }
        assertTrue(old.supersedes(null, false))
        assertTrue(latest.supersedes(old, true))
        assertFalse(old.supersedes(latest, false))
        assertFalse(latest.copy(id = "reconnected", publishedAt = 1000L).supersedes(latest, true))
        assertFalse(latest.supersedes(latest, false))
        assertEquals(stopped, latest.config)
    }

    @Test fun legacyUnversionedHeadStillUsesPublicationTime() {
        val a = FrameworkConfigSnapshot(SpoofConfig(), "legacy", 50, "a")
        assertTrue(a.copy(id = "b", publishedAt = 60).supersedes(a, true))
        assertFalse(a.copy(id = "b", publishedAt = 40).supersedes(a, true))
    }
}
