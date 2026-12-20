package io.nexora.mock

import io.nexora.mock.auth.Pairing
import io.nexora.mock.extras.LiveProcess
import io.nexora.mock.extras.ProcessesUi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProcessControlTest {
    private val row = LiveProcess("worker", 100, "45", "user", null, null,
        "00000000-0000-0000-0000-000000000001", "S", "allowed", 1000L)
    private val snapshot = ProcessesUi(listOf(row), 100, false)

    @Test fun sendsIdentityOnceAndNeverClaimsExit() = runBlocking {
        val reply = CompletableDeferred<String>()
        var calls = 0
        var refreshes = 0
        val client = ProcessControl("admin", { snapshot }, { true }, { refreshes++ }) {
            val json = JSONObject(String(it))
            assertEquals(row.bootId, json.getString("boot_id"))
            assertEquals(45L, json.getLong("start_ticks"))
            assertEquals(100, json.getInt("pid"))
            assertEquals("terminate", json.getString("action"))
            calls++
            reply.await()
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { client.perform(row, "terminate") }
        assertTrue(client.perform(row, "terminate").contains("pending"))
        reply.complete("sent")
        assertTrue(pending.await().startsWith("Signal sent"))
        assertEquals(1, calls)
        assertEquals(1, refreshes)
    }

    @Test fun disconnectedChangedAndDeniedRequestsFailClosed() = runBlocking {
        var online = false
        var calls = 0
        val client = ProcessControl("admin", { snapshot }, { online }, {}) {
            calls++
            if (calls == 1) "permission_denied" else throw java.io.IOException()
        }
        assertTrue(client.perform(row, "terminate").contains("Disconnected"))
        online = true
        assertTrue(client.perform(row.copy(start = "46"), "terminate").contains("changed"))
        assertTrue(client.perform(row, "9").contains("unavailable"))
        assertEquals(0, calls)
        assertTrue(client.check(row)!!.contains("Permission denied"))
        assertTrue(client.perform(row, "suspend").contains("unavailable"))
        assertEquals(2, calls)
    }

    @Test fun warmNavigationRetainsRowsAndFailsClosedOnRefreshError() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val session = MetricSession("id", Pairing.manual("https://100.79.120.231:8443", "AB01".repeat(16)),
            fetch = { _, _, _, _ -> error("unexpected") }, fetchProcesses = {
                if (++calls > 1) { gate.await(); error("offline") }
                JSONObject("""{"timestamp_ms":1,"total":1,"processes":[
                    {"name":"worker","owner":"user","pid":100,"start_ticks":45}]}""")
            })
        val first = launch { session.observeProcesses() }
        withTimeout(5000) { session.processes.first { it.rows.isNotEmpty() } }
        first.cancelAndJoin()
        val second = launch { session.observeProcesses() }
        assertEquals(100, session.processes.value.rows.single().pid)
        gate.complete(Unit)
        val stale = withTimeout(5000) { session.processes.first { it.error != null } }
        assertEquals(100, stale.rows.single().pid)
        second.cancelAndJoin()
    }
}
