package io.nexora.mock.home

import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.design.*
import io.nexora.mock.monitoring.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class DashboardDataTest {
    @Test fun uptimeUsesSystemSeconds() {
        assertEquals("0m 0s", formatUptime(0))
        assertEquals("45m 21s", formatUptime(2721))
        assertEquals("6h 32m", formatUptime(23520))
        assertEquals("3d 14h", formatUptime(309600))
    }

    @Test fun physicalCapacitySeparatesUsedAvailableAndUnallocated() {
        val state = InMemoryDemoRepository().state.value
        val spaces = storageSpaces(state)
        val nvme = spaces.single { it.id == "nvme0n1" }
        assertEquals(nvme.total, nvme.used!! + nvme.available!! + nvme.unallocated!! + nvme.unmeasured)
        assertEquals(0L, nvme.unmeasured)
        assertEquals(state.drives.size, spaces.size)
        assertNull(spaces.find { it.id == "tmpfs" })
        val filesystem = state.filesystems.first { it.partitionId != null }
        val expectedDrive = state.partitions.single { it.id == filesystem.partitionId }.driveId
        assertEquals(expectedDrive, selectedStorageSpace(state, spaces, filesystem.id)?.id)
        val archive = spaces.single { it.id == "sdc" }
        assertNull(archive.used); assertNull(archive.available)
        assertEquals(archive.total, archive.unallocated!! + archive.unmeasured)
    }
    @Test fun decimationRetainsNullBoundariesAndOneSampleSpikes() {
        val points = (0..800).map { TelemetryPoint(Instant.ofEpochSecond(it.toLong()), when(it) {
            in 244..246 -> null; 250 -> 180.0; 263 -> -1.0; else -> 4.0
        }) }
        val reduced = reduceForChart(points, 32)
        assertTrue(reduced.size < points.size)
        assertTrue(reduced.containsAll(listOf(points.first(), points.last(), points[244], points[246], points[250], points[263])))
        assertEquals(reduced.sortedBy { it.at }, reduced)
        assertEquals(0, nearestAt(points, -5)); assertEquals(800, nearestAt(points, 9999)); assertEquals(246, nearestAt(points, 246))
    }
    @Test fun windowsUseTimeNotSampleCount() {
        val repo = InMemoryDemoRepository(); repo.advance(600)
        val state = repo.state.value
        for (range in MonitorRange.entries) {
            val samples = state.history.window(state.now, range.seconds)
            assertTrue(samples.first().at >= state.now.minusSeconds(range.seconds)); assertEquals(state.now, samples.last().at)
        }
        assertEquals(13, state.history.window(state.now, 60).size)
    }
}
