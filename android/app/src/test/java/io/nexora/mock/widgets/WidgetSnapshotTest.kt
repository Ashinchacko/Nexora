package io.nexora.mock.widgets

import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppsSeed
import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.demo.PowerAction
import io.nexora.mock.decodeStorage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WidgetSnapshotTest {
    private val demo = InMemoryDemoRepository()
    private val apps = AppsSeed.state()
    private val live = decodeStorage(JSONObject("""
        {"timestamp_ms":1750000000100, "devices":[
          {"id":"member_a","device":"sda","name":"Member A","raid_ids":["array_a"],"health":"healthy","capacity_bytes":9000},
          {"id":"system","device":"nvme0n1","name":"System NVMe","health":"healthy","capacity_bytes":7500}
         ], "arrays":[{"id":"array_a","device":"md127","name":"Data","kind":"md","health":"warning",
          "capacity_bytes":8700,"filesystem_total_bytes":8200,"used_bytes":2000,"available_bytes":5900,
          "sync_action":"recover","sync_progress_percent":25}]}
    """))

    @Test
    fun projectsExistingTelemetryAndDoesNotCountMirrorMembers() {
        val host = demo.state.value
        val snapshot = projectWidgetSnapshot(host, apps, null, 100, live)
        assertEquals(host.host.name, snapshot.hostname)
        assertEquals(host.current.cpuPercent, snapshot.cpuPercent)
        assertEquals(host.current.at.toEpochMilli(), snapshot.samples.last().atMillis)
        assertTrue(snapshot.interfaces.isEmpty())
        assertEquals(7, snapshot.runningContainers)
        assertEquals(100L, snapshot.updatedAtMillis)
        assertTrue(snapshot.storage.none { it.id == "member_a" })
        assertTrue(snapshot.storage.any { it.id == "system" })
        assertEquals(8200L, snapshot.storage.single { it.id == "array_a" }.totalBytes)
        assertEquals(snapshot, WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun shutdownHidesCurrentSamplesButPreservesHistoryAndUnknownData() {
        demo.power(PowerAction.Shutdown, confirmed = true)
        val snapshot = projectWidgetSnapshot(demo.state.value, apps, "missing", 200)
        assertEquals(WidgetServerStatus.Shutdown, snapshot.status)
        assertNull(snapshot.cpuPercent)
        assertNull(snapshot.ramPercent)
        assertNull(snapshot.uptimeSeconds)
        assertTrue(snapshot.interfaces.all { it.downBytesPerSecond == null && it.upBytesPerSecond == null })
        assertTrue(snapshot.samples.all { it.cpuPercent == null })
        assertTrue(snapshot.samples.all { it.ramPercent == null })
        assertTrue(snapshot.samples.all { it.network.isEmpty() })
        assertEquals(snapshot, WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun rebuildUsesMeasuredMdProgress() {
        val snapshot = projectWidgetSnapshot(demo.state.value, apps, null, 300, live)
        assertEquals(25, snapshot.storage.single { it.id == "array_a" }.rebuildPercent)
    }

    @Test
    fun oldPreviewCacheAndMissingLiveInventoryDoNotShowStorage() {
        val snapshot = projectWidgetSnapshot(demo.state.value, apps, null, 300, live)
        val legacy = JSONObject(WidgetSnapshotCodec.encode(snapshot)).apply { remove("liveStorage") }
        assertTrue(WidgetSnapshotCodec.decode(legacy.toString()).storage.isEmpty())
        val unavailable = projectWidgetSnapshot(demo.state.value, apps, null, 400)
        assertTrue(unavailable.storage.isEmpty())
        assertEquals(WidgetHealth.Unknown, unavailable.storageHealth)
    }

    @Test
    fun launcherResizeUsesLargerTypographyOnlyWithEnoughRoom() {
        assertEquals(WidgetLayout.Compact, widgetLayout(108.dp, 102.dp))
        assertEquals(WidgetLayout.Standard, widgetLayout(280.dp, 125.dp))
        val expanded = widgetLayout(280.dp, 250.dp)
        assertEquals(WidgetLayout.Expanded, expanded)
        assertTrue(expanded.value > WidgetLayout.Standard.value)
        assertTrue(expanded.title > WidgetLayout.Standard.title)
    }
}
