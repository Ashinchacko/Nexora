package io.nexora.mock.extras

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProcessesTest {
    private val sample = decodeProcesses(JSONObject("""{
        "timestamp_ms":1,"total":4,"processes":[
        {"pid":42,"start_ticks":4,"name":"Audio","owner":"alice","cpu_percent":203.5,"rss_bytes":1048576},
        {"pid":7,"start_ticks":5,"name":"worker","owner":"BOB","cpu_percent":0,"rss_bytes":25165824},
        {"pid":103,"start_ticks":2,"name":"Worker","owner":"ALICE","cpu_percent":null,"rss_bytes":null},
        {"pid":13,"start_ticks":6,"name":"render","owner":"bob","cpu_percent":3,"rss_bytes":100}
    ]}"""))

    @Test fun searchesNameOwnerAndPid() {
        assertEquals(listOf(7, 103), processResults(sample.rows, "WORKER", ProcessSort.CPU, false).map { it.pid })
        assertEquals(listOf(42, 103), processResults(sample.rows, "alice", ProcessSort.CPU, false).map { it.pid })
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
        assertEquals(":42:4", sample.rows[0].key)
    }

    @Test fun handlesLargeListsAndStableIdentities() {
        val rows = (1..10000).map { sample.rows.first().copy(pid = it) }
        assertEquals(10000, processResults(rows, "alice", ProcessSort.CPU, true).size)
        assertEquals(10000, rows.map(LiveProcess::key).toSet().size)
    }

    @Test fun decodesProcessStateAndIdentity() {
        val live = decodeProcesses(JSONObject("""{
            "timestamp_ms":1,"boot_id":"boot","total":1,"processes":[
            {"pid":42,"start_ticks":4,"name":"Audio","owner":"alice","state":"S","control":"allowed","owner_uid":1000}
        ]}""")).rows.single()
        assertEquals("boot:42:4", live.key)
        assertEquals(1000L, live.ownerUid)
        assertTrue(live.candidate)
        assertEquals("Sleeping", processStateLabel(live.state))
        val labels = mapOf("R" to "Running", "I" to "Idle", "T" to "Stopped", "t" to "Stopped",
            "D" to "Uninterruptible sleep", "Z" to "Zombie", "X" to "Unknown", "" to "Unknown")
        labels.forEach { (code, expected) -> assertEquals(expected, processStateLabel(code)) }
        assertFalse(sample.rows.first().candidate)
    }

    private val process = sample.rows.first().copy(state = "S", control = "allowed", bootId = "boot", ownerUid = 1000L)

    @Test fun gatesActionsByStateAndProtection() {
        assertTrue(process.canPerform("suspend"))
        assertFalse(process.canPerform("resume"))
        val stopped = process.copy(state = "T")
        assertFalse(stopped.canPerform("suspend"))
        assertTrue(stopped.canPerform("resume"))
        assertFalse(stopped.canPerform("9"))
        val blocked = listOf(process.copy(bootId = ""), process.copy(pid = 1), process.copy(ownerUid = 0L),
            process.copy(ownerUid = null), process.copy(start = "0")) +
            listOf("protected", "services", "podman", "denied", "unknown").map { process.copy(control = it) } +
            listOf("Z", "t", "?").map { process.copy(state = it) }
        blocked.forEach { row -> ProcessAction.entries.forEach { assertFalse(row.canPerform(it.verb)) } }
    }

    @Test fun cancelAndDuplicateConfirmCannotSendActions() {
        val sent = mutableListOf<String>()
        for (action in listOf(ProcessAction.Suspend, ProcessAction.Terminate, ProcessAction.Force)) {
            val cancelled = ProcessConfirmation(action)
            cancelled.cancel()
            cancelled.acknowledged = true
            cancelled.confirm(process) { sent.add(it) }
        }
        assertTrue(sent.isEmpty())
        val force = ProcessConfirmation(ProcessAction.Force)
        force.confirm(process) { sent.add(it) }
        assertTrue(sent.isEmpty())
        force.acknowledged = true
        repeat(2) { force.confirm(process) { sent.add(it) } }
        assertEquals(listOf("force-terminate"), sent)
    }
}
