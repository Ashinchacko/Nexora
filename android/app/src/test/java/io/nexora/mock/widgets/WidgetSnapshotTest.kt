package io.nexora.mock.widgets

import androidx.compose.ui.unit.dp
import io.nexora.mock.apps.data.AppsSeed
import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.demo.PowerAction
import io.nexora.mock.raid.data.RaidJob
import io.nexora.mock.raid.data.RaidJobKind
import io.nexora.mock.raid.data.RaidSeed
import org.junit.Assert.*
import org.junit.Test

class WidgetSnapshotTest {
    private val demo = InMemoryDemoRepository()
    private val raid = RaidSeed.state()
    private val apps = AppsSeed.state()

    @Test
    fun projectsExistingTelemetryAndDoesNotCountMirrorMembers() {
        val host = demo.state.value
        val snapshot = projectWidgetSnapshot(host, raid, apps, "enp3s0", 100)
        assertEquals(host.host.name, snapshot.hostname)
        assertEquals(host.current.cpuPercent, snapshot.cpuPercent)
        assertEquals(host.current.at.toEpochMilli(), snapshot.samples.last().atMillis)
        assertEquals(host.current.network.getValue("enp3s0").readBytesPerSecond,
            snapshot.interfaces.single { it.id == "enp3s0" }.downBytesPerSecond)
        assertEquals(7, snapshot.runningContainers)
        assertEquals(100L, snapshot.updatedAtMillis)
        val members = raid.arrays.flatMap { it.members }.map { it.driveId }.toSet()
        assertTrue(snapshot.storage.none { it.id in members })
        assertTrue(snapshot.storage.any { it.id == RaidSeed.SYSTEM })
        assertEquals(4 * RaidSeed.TB, snapshot.storage.single { it.id == RaidSeed.DATA }.totalBytes)
        assertEquals(snapshot, WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun shutdownHidesCurrentSamplesButPreservesHistoryAndUnknownData() {
        demo.power(PowerAction.Shutdown, confirmed = true)
        val snapshot = projectWidgetSnapshot(demo.state.value, raid, apps, "missing", 200)
        assertEquals(WidgetServerStatus.Shutdown, snapshot.status)
        assertNull(snapshot.cpuPercent)
        assertNull(snapshot.ramPercent)
        assertNull(snapshot.uptimeSeconds)
        assertTrue(snapshot.interfaces.all { it.downBytesPerSecond == null && it.upBytesPerSecond == null })
        assertTrue(snapshot.samples.all { it.cpuPercent == null })
        assertTrue(snapshot.samples.all { it.ramPercent == null })
        assertTrue(snapshot.samples.any { it.network.isNotEmpty() })
        assertEquals(snapshot, WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun rebuildUsesSharedJobProgress() {
        val rebuilding = raid.copy(jobs = listOf(RaidJob("rebuild", RaidSeed.DATA, RaidJobKind.Rebuild, 1000, 250)))
        val snapshot = projectWidgetSnapshot(demo.state.value, rebuilding, apps, null, 300)
        assertEquals(25, snapshot.storage.single { it.id == RaidSeed.DATA }.rebuildPercent)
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
