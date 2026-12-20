package io.nexora.mock.extras

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProcessesTest {
    private val sample = decodeProcesses(JSONObject("""{
        "timestamp_ms":1,"total":4,"processes":[
        {"pid":42,"start_ticks":4,"name":"Audio","owner":"alice","state":"R","cpu_percent":203.5,"rss_bytes":1048576},
        {"pid":7,"start_ticks":5,"name":"worker","owner":"BOB","cpu_percent":0,"rss_bytes":25165824},
        {"pid":103,"start_ticks":2,"name":"Worker","owner":"ALICE","cpu_percent":null,"rss_bytes":null},
        {"pid":13,"start_ticks":6,"name":"render","owner":"bob","cpu_percent":3,"rss_bytes":100}
    ]}"""))

    @Test fun searchesNameOwnerAndPid() {
        assertEquals(listOf(7, 103), processResults(sample.rows, "WORKER", ProcessSort.CPU, false).map { it.pid })
        assertEquals(listOf(42, 103), processResults(sample.rows, "alice", ProcessSort.Memory, true).map { it.pid })
        assertEquals(listOf(103), processResults(sample.rows, "103", ProcessSort.CPU, false).map { it.pid })
        assertTrue(processResults(sample.rows, "missing", ProcessSort.CPU, true).isEmpty())
    }

    @Test fun respectsBothDirectionsAndPlacesMissingMeasurementsLast() {
        val expected = mapOf(
            ProcessSort.CPU to (listOf(7, 13, 42, 103) to listOf(42, 13, 7, 103)),
            ProcessSort.Memory to (listOf(13, 42, 7, 103) to listOf(7, 42, 13, 103)),
        )
        for ((sort, ids) in expected) {
            assertEquals(ids.first, processResults(sample.rows, "", sort, false).map { it.pid })
            assertEquals(ids.second, processResults(sample.rows, "", sort, true).map { it.pid })
        }
        assertNull(sample.rows[2].rss)
        assertEquals("42:4", sample.rows[0].key)
    }

    @Test fun displaysKernelStatesAndToleratesOlderServers() {
        val labels = mapOf(
            "R" to "Running", "S" to "Sleeping", "I" to "Idle", "T" to "Stopped", "t" to "Stopped",
            "D" to "Uninterruptible sleep", "Z" to "Zombie", "X" to "Dead", "P" to "Parked", "?" to "Unknown",
        )
        for ((state, label) in labels) assertEquals(label, processStateLabel(state))
        assertEquals("Running", processStateLabel(sample.rows[0].state))
        assertEquals("Unknown", processStateLabel(sample.rows[1].state))
    }

    @Test fun handlesLargeListsAndStableIdentities() {
        val rows = (1..10000).map { sample.rows.first().copy(pid = it) }
        assertEquals(10000, processResults(rows, "alice", ProcessSort.CPU, true).size)
        assertEquals(10000, rows.map(LiveProcess::key).toSet().size)
    }
}
