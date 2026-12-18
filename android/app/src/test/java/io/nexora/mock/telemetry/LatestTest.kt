package io.nexora.mock.telemetry

import java.time.Instant
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LatestTest {
    @Test fun rawUnitsAndHostClock() {
        val data = parseLatest(fixture("latest_healthy"))
        assertEquals("fixture-boot-a", data.bootId)
        assertEquals(3600L, data.host.uptimeSeconds)
        assertEquals(Instant.parse("2030-01-01T11:59:55Z"), data.cpu.observedAt)
        assertEquals(0.0, data.cpu.value!!.logicalCpus.first().utilizationPercent)
        assertEquals(17179869184L, data.memory.value!!.totalBytes)
        assertEquals(0L, data.swap.value!!.totalBytes)
        assertEquals(46.2, data.temperature.value!!.single().celsius)
        assertEquals(16000.0, data.network.value!!.single().rxBytesPerSecond)
        assertEquals(0.0, data.network.value.single().txBytesPerSecond)
        assertEquals(21474836480L, data.storage.value!!.volumes.single().usedBytes)
        assertNull(data.storage.value.unallocatedBytes)
        assertEquals(4096.0, data.diskIo.value!!.single().readBytesPerSecond)
    }

    @Test fun preservesGapsAndStaleValues() {
        val data = parseLatest(fixture("latest_partial_stale"))
        assertEquals(Freshness.STALE, data.cpu.state)
        assertEquals(25.0, data.cpu.value!!.utilizationPercent, 0.0)
        assertNull(data.network.value!!.single().txBytesPerSecond)
        assertEquals("permission_denied", data.diskIo.reason)
        assertNull(data.diskIo.value)
        val reboot = parseLatest(fixture("latest_no_observation"))
        assertNotEquals(data.bootId, reboot.bootId)
        assertEquals("warming_up", reboot.cpu.reason)
        assertNull(reboot.cpu.observedAt)
        assertEquals(reboot, reboot.stale())
    }

    @Test fun agesFromObservationAndPreservesClock() {
        val data = parseLatest(fixture("latest_healthy"))
        val caps = parseCapabilities(fixture("capabilities_partial"))
        assertEquals("denied", caps.metrics.getValue("disk_io").state)
        val aged = data.aged(data.servedAt.plusSeconds(11), caps)
        assertEquals(Freshness.STALE, aged.cpu.state)
        assertEquals(data.cpu.observedAt, aged.cpu.observedAt)
        assertEquals(Freshness.FRESH, aged.storage.state)
        assertEquals(Freshness.STALE, aged.stale().storage.state)
        assertThrows(IllegalArgumentException::class.java) {
            data.aged(data.servedAt, caps.copy(serverId = UUID.randomUUID()))
        }
    }

    @Test fun unknownStatesAreUnavailableAndFractionalBytesRejected() {
        val root = JSONObject(fixture("latest_healthy"))
        val metrics = root.getJSONObject("metrics")
        metrics.getJSONObject("cpu").put("state", "future")
        assertNull(parseLatest(root.toString()).cpu.value)
        metrics.getJSONObject("memory").getJSONObject("value").put("used_bytes", 1.5)
        assertThrows(IllegalArgumentException::class.java) { parseLatest(root.toString()) }
    }
}
