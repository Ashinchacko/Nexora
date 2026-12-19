package io.nexora.mock

import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NetworkMetricsTest {
    private fun snapshot() = JSONObject("""{"timestamp_ms":1800000000000,"primary_index":8,"interfaces":[
        {"index":7,"name":"overlay","type":"NetBird","link_status":"unknown","addresses":["100.70.1.1/16"]},
        {"index":8,"name":"uplink","type":"Ethernet","link_status":"up","addresses":["192.0.2.5/24","2001:db8::1/64"],
        "total_received_bytes":8589934592,"link_speed_mbps":2500,"download_bytes_per_second":0,"upload_bytes_per_second":0.25}]}""")

    @Test fun primaryAndSelectionNeverMixCounters() {
        val nic = requireNotNull(decodeNetwork(snapshot(), "").selected)
        assertEquals(8, nic.index)
        assertEquals(2, nic.addresses.size)
        assertEquals(8589934592L, nic.receivedBytes)
        assertEquals(2500L, nic.speedMbps)
        assertEquals(0.0, nic.download)
        assertEquals(0.25, nic.upload)
        val tunnel = requireNotNull(decodeNetwork(snapshot(), "overlay").selected)
        assertNull(tunnel.download)
        assertNull(tunnel.speedMbps)
        val removed = decodeNetwork(snapshot(), "absent")
        assertNull(removed.selected)
        assertEquals(2, removed.interfaces.size)
        assertNotNull(removed.error)
    }

    @Test fun rejectsCrossInterfaceHistoryAndPreservesGaps() {
        val data = JSONObject("""{"timestamp_ms":1800000000000,"index":8,"samples":[
           {"timestamp_ms":1799999997000,"download_bytes_per_second":null,"upload_bytes_per_second":0},
           {"timestamp_ms":1800000000000,"download_bytes_per_second":5.75,"upload_bytes_per_second":null}]}""")
        for (range in MonitorRange.entries) {
            assertTrue(runCatching { decodeNetworkHistory(data, range, 7) }.isFailure)
            val (_, samples) = decodeNetworkHistory(data, range, 8)
            assertNull(samples.first().download)
            assertEquals(0.0, samples.first().upload)
            assertEquals(5.75, samples.last().download)
        }
    }
}
