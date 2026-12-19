package io.github.amahteru.locationspoofer.xposed.utils

import android.content.SharedPreferences
import io.github.amahteru.locationspoofer.model.ConfigEnvelope
import io.github.amahteru.locationspoofer.model.SpoofConfig
import io.github.amahteru.locationspoofer.utils.FrameworkConfigChannel
import io.github.amahteru.locationspoofer.utils.StepEngine
import java.lang.reflect.Proxy
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FrameworkConfigSnapshotTest {
    @Test fun revisionResetAcceptsANewerStopAndRejectsRetriesFromThePreviousInstall() {
        val start = StepEngine.transition(null, SpoofConfig(active = true), 10, 100, 1)
        val patch = StepEngine.transition(start, start.copy(mockWifi = false), 11, 101, 1)
        val reset = StepEngine.transition(null, SpoofConfig(), 12, 5, 1)
        val running = FrameworkConfigSnapshot(patch, "prefs", 101, "running")
        val stop = FrameworkConfigSnapshot(reset, "head", 5, "stop")
        assertTrue(stop.supersedes(running, true))
        assertFalse(running.copy(publishedAt = 1000).supersedes(stop, false))
        val reboot = StepEngine.transition(null, SpoofConfig(active = true), 1, 1, 2)
        assertTrue(FrameworkConfigSnapshot(reboot, "prefs", 1, "new").supersedes(stop, false))
        val legacy = patch.copy(stepAnchor = patch.stepAnchor!!.copy(lineage = ""))
        assertFalse(running.copy(config = legacy).supersedes(stop, false))
    }

    @Test fun stalePreferencesNeverFlashBeforeNewerHeadAndConsumerFailureIsRetried() {
        val start = StepEngine.transition(null, SpoofConfig(active = true), 10, 100, 1)
        val stop = StepEngine.transition(start, SpoofConfig(), 20, 110, 1)
        fun encode(c: SpoofConfig) = Json.encodeToString(
            ConfigEnvelope(FrameworkConfigChannel.VERSION, "rev-${c.motionRevision}", 1,
                payload = Json.encodeToString(c))
        )
        val prefs = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> encode(start)
                "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
                else -> error("Unexpected preferences method: ${method.name}")
            }
        } as SharedPreferences
        var fail = true
        val seen = mutableListOf<SpoofConfig>()
        val errors = mutableListOf<Exception>()
        FrameworkConfigReceiver(
            getPreferences = { prefs }, readFile = { error("inline") },
            onConfig = { if (fail) error("retry") else seen.add(it.config) },
            onError = { errors.add(it) }, readHead = { encode(stop) }
        ).use { receiver ->
            receiver.refresh()
            assertEquals(1, errors.size)
            fail = false
            receiver.refresh()
            receiver.refresh()
            assertEquals(listOf(stop), seen)
        }
    }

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
