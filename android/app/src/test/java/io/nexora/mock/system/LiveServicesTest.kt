package io.nexora.mock.system

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveServicesTest {
    private val units = decodeServices(JSONObject("""{"services":[
        {"id":"snapshot.service","status":"active_exited","description":"Snapshot backup"},
        {"id":"worker.service","status":"running"},
        {"id":"backup.service","status":"failed"},
        {"id":"archive.service","status":"stopped","description":"Backup archive"},
        {"id":"sync.service","status":"activating"},
        {"id":"template@.service","status":"unknown"}
    ]}"""))

    @Test fun filtersKeepOneshotAndTransitionalStatesOutOfRunningAndStopped() {
        assertEquals(6, serviceResults(units, "All", "", "Name ↑").size)
        assertEquals(listOf("worker.service"), serviceResults(units, "Running", "", "Name ↑").map { it.id })
        assertEquals(listOf("archive.service"), serviceResults(units, "Stopped", "BACKUP", "Name ↑").map { it.id })
        assertEquals(listOf("backup.service"), serviceResults(units, "Failed", "backup", "Name ↑").map { it.id })
    }

    @Test fun filtersCombineWithDeterministicSort() {
        assertEquals(listOf("snapshot.service", "backup.service", "archive.service"),
            serviceResults(units, "All", "  BACKUP ", "Name ↓").map { it.id })
        assertEquals(listOf("active_exited", "failed", "stopped"),
            serviceResults(units, "All", "backup", "Status").map { it.status })
    }
    @Test fun inventoryKeepsCompletionAndScopedLogsSeparateFromRuntimeActions() {
        val unit = decodeServices(JSONObject("""{"services":[{
            "id":"snapshot.service","status":"stopped","completed":true,
            "logs_available":true,"allowed_actions":["start","reload","enable"]
        }]}""")).single()

        assertEquals("stopped", unit.status)
        assertEquals(true, unit.completed)
        assertEquals(true, unit.logsAvailable)
        assertEquals(listOf("start"), unit.actions)
    }
}
