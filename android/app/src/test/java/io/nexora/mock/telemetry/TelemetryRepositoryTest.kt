package io.nexora.mock.telemetry

import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.transport.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class TelemetryRepositoryTest {
    private val demo = InMemoryDemoRepository()
    private val server = UUID.fromString("00000000-0000-4000-8000-000000000001")
    private var now = Instant.parse("2030-01-01T12:00:00Z")
    private var elapsed = 0L
    private val cpu = HistoryQuery(now.minusSeconds(15), now, 15, listOf(Series.CPU))
    private var latest: suspend () -> Reply = { Reply(200, fixture("latest_healthy")) }
    private var historyStatus = 200
    private var history = fixture("history_cpu_extrema")
    private var admin = "fixture-admin-1"

    private suspend fun signedIn(profile: String = "home"): SessionClient {
        val vault = object : Vault {
            var stored: String? = null
            override fun write(value: String) { stored = value }
            override fun read() = stored
            override fun clear() { stored = null }
        }
        val wire = Wire { request ->
            when {
                request.path == "/api/info" -> Reply(200, fixture("discovery_supported"))
                request.method == "POST" -> Reply(201, fixture("sign_in"))
                request.method == "DELETE" -> Reply(204, "")
                request.path == "/api/v1/session" ->
                    Reply(200, fixture("session_active").replace("fixture-admin-1", admin))
                else -> {
                    assertEquals("<fixture-bearer>", request.token)
                    when (request.path) {
                        "/api/v1/capabilities" -> Reply(200, fixture("capabilities_partial"))
                        "/api/v1/metrics/latest" -> latest()
                        cpu.path(now) -> Reply(historyStatus, history)
                        else -> error("Unexpected route")
                    }
                }
            }
        }
        return SessionClient(wire, server, vault, { now }, {}, profile).also {
            it.signIn("fixture-admin", "<fixture-password>")
        }
    }

    private fun scenario(block: suspend TelemetryRepository.() -> Unit) = runBlocking {
        withTimeout(10000) {
            val repository = TelemetryRepository(this, demo, { elapsed }, { now })
            try { repository.block() } finally { repository.close() }
        }
    }

    private val TelemetryRepository.liveState get() = state.value as MonitoringState.Live

    @Test fun switchingProvidersNeverSubstitutesDemoForLive() = scenario {
        val original = demo.state.value
        assertEquals(original, (state.value as MonitoringState.Demo).snapshot)
        selectLive(signedIn())
        assertNull(liveState.latest)
        refresh(cpu).join()
        assertEquals("home", liveState.profile)
        assertEquals("fixture-admin-1", liveState.session!!.adminId)
        assertEquals("fixture-boot-a", liveState.history!!.bootId)
        demo.advance()
        assertEquals(server, liveState.latest!!.serverId)
        selectDemo()
        assertNotEquals(original, (state.value as MonitoringState.Demo).snapshot)
        demo.advance()
        state.first { it == MonitoringState.Demo(demo.state.value) }
    }

    @Test fun ageUsesElapsedTimeAndOfflineCachePreservesTimestamps() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        val original = liveState.latest!!
        assertEquals(Freshness.FRESH, original.cpu.state)
        elapsed += 11000
        ageCache()
        assertEquals(Freshness.STALE, liveState.latest!!.cpu.state)
        latest = { Reply(503, fixture("latest_service_unavailable")) }
        refresh().join()
        assertEquals(Failure.UNAVAILABLE, liveState.failure)
        assertEquals(original.storage.observedAt, liveState.latest!!.storage.observedAt)
        assertEquals(Freshness.STALE, liveState.latest!!.storage.state)
        assertNotNull(liveState.history)
        latest = { Reply(200, fixture("latest_healthy")) }
        refresh().join()
        assertNull(liveState.failure)
        assertEquals(Freshness.FRESH, liveState.latest!!.cpu.state)
    }

    @Test fun rebootDropsPreviousHistoryAndRetainsMissingSamples() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        assertNotNull(liveState.history)
        latest = { Reply(200, fixture("latest_no_observation")) }
        refresh().join()
        assertEquals("fixture-boot-b", liveState.latest!!.bootId)
        assertNull(liveState.latest!!.cpu.value)
        assertNull(liveState.history)
    }

    @Test fun rejectsHistoryFromDifferentBoot() = scenario {
        history = history.replace("fixture-boot-a", "another-boot")
        selectLive(signedIn())
        refresh(cpu).join()
        assertEquals(Failure.INVALID_RESPONSE, liveState.failure)
        assertNull(liveState.latest)
        assertNull(liveState.history)
    }

    @Test fun changedIdentityAndChangedAccountClearCachedData() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        latest = { Reply(200, fixture("latest_healthy").replace(server.toString(), UUID.randomUUID().toString())) }
        refresh().join()
        assertEquals(Failure.WRONG_SERVER, liveState.failure)
        assertNull(liveState.latest)
        assertNull(liveState.history)
        latest = { Reply(200, fixture("latest_healthy")) }
        refresh().join()
        assertNotNull(liveState.latest)
        admin = "different-admin"
        refresh().join()
        assertEquals(Failure.SIGN_IN_REQUIRED, liveState.failure)
        assertNull(liveState.latest)
    }

    @Test fun expirationEvictsCacheWithoutAnotherRequest() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        now = liveState.session!!.expires
        ageCache()
        assertEquals(Failure.SIGN_IN_REQUIRED, liveState.failure)
        assertNull(liveState.history)
        assertNull(liveState.latest)
    }

    @Test fun missingHistoryResourceKeepsTheCurrentOverview() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        assertNotNull(liveState.history)
        historyStatus = 404
        history = fixture("history_unknown_device")
        refresh(cpu).join()
        assertEquals(Failure.RESOURCE_NOT_FOUND, liveState.failure)
        assertNotNull(liveState.latest)
        assertNull(liveState.history)
    }

    @Test fun remoteRevocationDropsAllReadingsAndRequiresSignIn() = scenario {
        selectLive(signedIn())
        refresh(cpu).join()
        assertNotNull(liveState.history)
        latest = { Reply(401, fixture("latest_missing_session")) }
        refresh().join()
        state.first { it is MonitoringState.Live && it.failure == Failure.SIGN_IN_REQUIRED }
        assertNull(liveState.session)
        assertNull(liveState.latest)
        assertNull(liveState.history)
    }

    @Test fun lateResponsesDiscardedOnProfileSwitchAndSignOut() = scenario {
        for (logout in listOf(false, true)) {
            val client = signedIn()
            selectLive(client)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            latest = {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                Reply(200, fixture("latest_healthy"))
            }
            val pending = refresh()
            started.await()
            if (logout) {
                assertTrue(client.signOut())
                state.first { it is MonitoringState.Live && it.failure == Failure.SIGN_IN_REQUIRED }
            } else selectLive(signedIn("other"))
            release.complete(Unit)
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(if (logout) "home" else "other", liveState.profile)
            assertNull(liveState.latest)
            assertNull(liveState.session)
        }
    }
}
