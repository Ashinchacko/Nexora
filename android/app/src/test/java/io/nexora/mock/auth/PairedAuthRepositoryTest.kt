package io.nexora.mock.auth

import io.nexora.mock.ServerMetrics
import io.nexora.mock.files.live.LiveFilesFailure
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import io.nexora.mock.monitoring.MonitorRange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PairedAuthRepositoryTest {
    private class Fixture : PairedTransport, PairingStorage {
        val first = Pairing.manual("https://100.79.120.231:8443", "AB01".repeat(16))
        val second = Pairing.manual("https://100.79.120.232:8443", "CD23".repeat(16))
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val bearer = "x".repeat(43)
        var time = 1_800_000_000_000L
        var elapsed = 1_000L
        var record: PairedRecord? = null
        var offline = false
        var badCredentials = false
        var invalidSession = false
        var rejectCa = false
        var rejectInvitation = false
        var rejectReauthentication = false
        var vaultWrites = 0
        var duringRequest: (String) -> Unit = {}

        fun repository() = PairedAuthRepository(this, this, { elapsed }, { time })

        override fun request(
            connection: PairedConnection, path: String, token: String?, payload: JSONObject?,
        ): JSONObject {
            calls += path
            if (offline) throw ApiFailure(0, "Server unreachable", connectivityFailure = true)
            duringRequest(path)
            return when (path) {
                "health" -> JSONObject().put("service", "nexora").put("status", "online")
                "auth/enroll" -> {
                    assertEquals("verified-ca", connection.ca)
                    assertNull(token)
                    assertEquals("A".repeat(43), payload?.getString("token"))
                    if (rejectInvitation) throw ApiFailure(403, "Invitation expired", code = "invitation_invalid")
                    account().put("token", bearer)
                }
                "admin/accounts" -> {
                    assertEquals(bearer, token)
                    JSONObject("""{"current_id":7,"administrators":[
                        {"id":7,"username":"owner","status":"active","devices":[]},
                        {"id":-5,"username":"second-admin","status":"pending","devices":[],"expires_at":1800001200}
                    ]}""")
                }
                "admin/remove" -> {
                    assertEquals(bearer, token)
                    assertEquals(-5L, payload?.getLong("account_id"))
                    assertEquals("a fixture password", payload?.getString("password"))
                    if (rejectReauthentication) throw ApiFailure(403, "Invalid password", code = "invalid_credentials")
                    JSONObject().put("ok", true)
                }
                "notifications?after=25" -> {
                    assertEquals(bearer, token)
                    JSONObject().put("notifications", org.json.JSONArray())
                }
                "notifications/read" -> {
                    assertEquals(bearer, token)
                    assertEquals("12", payload?.get("id"))
                    assertEquals("acknowledge", payload?.getString("action"))
                    JSONObject()
                }
                "auth/login" -> {
                    assertNotNull(connection.ca)
                    assertNull(token)
                    assertNotNull(payload)
                    if (badCredentials) throw ApiFailure(401, "Invalid credentials")
                    account().put("token", bearer)
                }
                "metrics/network/history?range=1m&interface=8", "metrics/network/history?range=1m&interface=7" -> {
                    assertEquals(bearer, token)
                    val index = path.substringAfterLast('=').toInt()
                    JSONObject("""{"index":$index,"timestamp_ms":$time,"samples":[
                        {"timestamp_ms":$time,"download_bytes_per_second":$index}]}""")
                }
                "metrics/cpu", "metrics/cpu/history?range=24h", "metrics/memory", "metrics/memory/history?range=24h",
                "metrics/network", "metrics/network/history?range=24h&interface=7",
                "storage/devices", "storage/devices/history?range=24h&id=0123456789abcdef0123456789abcdef" -> {
                    assertEquals(bearer, token)
                    assertEquals("verified-ca", connection.ca)
                    if (invalidSession) throw ApiFailure(401, "Session expired")
                    if (path == "metrics/network") JSONObject("""{"timestamp_ms":$time,"primary_index":7,"interfaces":[
                        {"index":7,"name":"wired","type":"Ethernet","link_status":"up"},
                        {"index":8,"name":"overlay","type":"NetBird","link_status":"up"}]}""")
                    else JSONObject()
                }
                "auth/me" -> {
                    assertEquals(bearer, token)
                    if (invalidSession) throw ApiFailure(401, "Session expired")
                    account()
                }
                "auth/logout" -> {
                    assertEquals(bearer, token)
                    JSONObject().put("revoked", true)
                }
                "files/locations", "files/mkdir" -> {
                    assertEquals(bearer, token)
                    assertEquals("verified-ca", connection.ca)
                    if (path == "files/mkdir") {
                        assertEquals("Example", payload?.getString("name"))
                        throw ApiFailure(409, "HTTP 409", code = "already_exists")
                    }
                    JSONObject().put("locations", org.json.JSONArray())
                }
                "server" -> {
                    assertEquals(bearer, token)
                    JSONObject().put("name", "Test Server").put("platform", "Arch Linux").put("hostname", "lab").put("uptime_seconds", 2721)
                }
                else -> error("Unexpected API path $path")
            }
        }

        private fun account() = JSONObject().put("username", "owner").put("id", 7).put("expires_at", time / 1000 + 3600)

        override fun retrieveCa(connection: PairedConnection): String {
            calls += "tls/ca"
            if (rejectCa) throw java.security.cert.CertificateException("Changed CA")
            return "verified-ca"
        }

        override fun read() = record
        override fun write(record: PairedRecord) {
            vaultWrites++
            this.record = record
        }
        override fun clear() { record = null }
    }

    @Test fun freshInstallAndFailedPairingNeverEnableLogin() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        assertTrue(repository.refresh() is AuthState.Unpaired)
        assertFalse(repository.signIn("owner", "fixture password", false).success)
        assertTrue(f.calls.isEmpty())

        f.rejectCa = true
        assertFalse(repository.pair(f.first).success)
        assertEquals(listOf("health", "tls/ca"), f.calls)
        assertNull(f.record)
        assertFalse(repository.hasCurrentAccess())
    }

    @Test fun verifiesAndPersistsConnectionBeforeAnyCredentials() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        assertTrue(repository.pair(f.first).success)
        assertEquals(listOf("health", "tls/ca"), f.calls)
        assertEquals("verified-ca", f.record?.connection?.ca)
        assertEquals(f.time, f.record?.connection?.lastVerifiedAt)
        assertEquals("100.79.120.231", f.record?.connection?.pairing?.ip)
        assertEquals(8443, f.record?.connection?.pairing?.port)
        assertTrue(repository.state.value is AuthState.SignedOut)
        assertFalse(repository.hasCurrentAccess())

        f.calls.clear()
        assertTrue(repository.signIn("owner", "fixture password", false).success)
        assertEquals(listOf("health", "auth/login", "server"), f.calls)
        assertEquals("Test Server", f.record?.connection?.server?.name)
        assertEquals("lab", f.record?.connection?.server?.hostname)
        assertEquals(2721L, f.record?.connection?.server?.uptimeSeconds)
        assertNull(f.record?.rememberedToken)
        assertTrue(repository.hasCurrentAccess())
    }

    @Test fun invitationCannotWritePairingBeforeTrustAndSuccessfulEnrollment() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        val code = ScannedPairing(f.first, "A".repeat(43))
        f.rejectCa = true
        assertFalse(repository.enroll(code, "an example passphrase", "Phone", true).success)
        assertEquals(listOf("health", "tls/ca"), f.calls)
        assertNull(f.record)

        f.rejectCa = false
        f.rejectInvitation = true
        assertTrue(repository.verifyInvitation(f.first).success)
        assertNull(f.record)
        assertFalse(repository.enroll(code, "an example passphrase", "Phone", true).success)
        assertNull(f.record)

        f.rejectInvitation = false
        assertTrue(repository.enroll(code, "an example passphrase", "Phone", true).success)
        assertEquals(f.bearer, f.record?.rememberedToken)
        assertEquals(7L, (repository.state.value as AuthState.SignedIn).session.administratorId)
        assertFalse(requireNotNull(f.record).connection.pairing.json().has("enrollment_token"))
    }

    @Test fun backgroundOnlyUsesRememberedAccountAndKeepsUIState() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        assertNull(repository.backgroundNotifications(after = 25))
        f.record = PairedRecord(PairedConnection(f.first, "verified-ca"), f.bearer)
        val expected = notificationScope(f.first, "owner", 7)
        val page = repository.backgroundNotifications(cursorFor = {
            assertEquals(expected, it)
            25L
        })
        assertEquals(expected, page?.first)
        assertEquals(AuthState.Restoring, repository.state.value)

        assertTrue(repository.refresh() is AuthState.SignedIn)
        val session = (repository.state.value as AuthState.SignedIn).session.id
        repository.notificationAction(session, "acknowledge", 12)
        f.duringRequest = { path -> if (path.startsWith("notifications?")) f.record = null }
        assertNull(repository.backgroundNotifications(after = 25))
    }

    @Test fun administratorManagementRequiresSessionAndKeepsItOnFailedReauthentication() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        assertTrue(repository.pair(f.first).success)
        assertTrue(repository.signIn("owner", "fixture password", false).success)
        val session = (repository.state.value as AuthState.SignedIn).session.id
        val directory = repository.administrators(session)
        assertEquals(7L, directory.currentId)
        assertEquals(2, directory.accounts.size)
        assertFalse(directory.accounts.last().active)
        assertEquals(1_800_001_200L, directory.accounts.last().expiresAt)

        f.rejectReauthentication = true
        val bad = runCatching {
            repository.manageAdministrator(session, AdministratorChange.Remove(-5), "a fixture password")
        }.exceptionOrNull() as ApiFailure
        assertEquals("invalid_credentials", bad.code)
        assertTrue(repository.state.value is AuthState.SignedIn)
        f.rejectReauthentication = false
        repository.manageAdministrator(session, AdministratorChange.Remove(-5), "a fixture password")
    }

    @Test fun verifiesSavedHealthEvenWithoutRememberedSession() = runBlocking {
        val f = Fixture()
        f.record = PairedRecord(PairedConnection(f.first, "verified-ca"), null)
        val restored = f.repository()
        f.offline = true
        assertTrue(restored.refresh() is AuthState.ConnectionLost)
        assertFalse(restored.signIn("owner", "fixture password", true).success)
        assertEquals(listOf("health"), f.calls)
        f.offline = false
        assertTrue(restored.refresh() is AuthState.SignedOut)
        assertFalse(restored.hasCurrentAccess())
    }

    @Test fun upgradesPreviouslyPairedRecordAndRestoresSavedSession() = runBlocking {
        val f = Fixture()
        f.record = PairedRecord(PairedConnection(f.first), f.bearer)
        val restored = f.repository()
        assertTrue(restored.refresh() is AuthState.SignedIn)
        assertTrue(restored.hasCurrentAccess())
        assertEquals(listOf("health", "tls/ca", "auth/me", "server"), f.calls)
        assertEquals("verified-ca", f.record?.connection?.ca)
        assertEquals(f.bearer, f.record?.rememberedToken)
    }

    @Test fun invalidCredentialsLeaveTheAppAtVerifiedSignIn() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        repository.pair(f.first)
        f.badCredentials = true
        assertEquals("Invalid credentials", repository.signIn("owner", "fixture password", true).message)
        assertTrue(repository.state.value is AuthState.SignedOut)
        assertFalse(repository.hasCurrentAccess())
        assertNull(f.record?.rememberedToken)
    }

    @Test fun disconnectAndNetworkChangeCloseAccessUntilServerRevalidation() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        repository.pair(f.first)
        repository.signIn("owner", "fixture password", true)
        f.offline = true
        assertTrue(repository.refresh() is AuthState.ConnectionLost)
        assertFalse(repository.hasCurrentAccess())
        f.offline = false
        f.duringRequest = { if (it == "auth/me") repository.networkChanged() }
        assertTrue(repository.refresh() is AuthState.ConnectionLost)
        assertFalse(repository.hasCurrentAccess())
        f.duringRequest = {}
        assertTrue(repository.refresh() is AuthState.SignedIn)
        assertTrue(repository.hasCurrentAccess())
    }

    @Test fun expiredServerSessionIsClearedDuringRestore() = runBlocking {
        val f = Fixture()
        f.record = PairedRecord(PairedConnection(f.first, "verified-ca"), f.bearer)
        val repository = f.repository()
        f.invalidSession = true
        assertTrue(repository.refresh() is AuthState.SignedOut)
        assertFalse(repository.hasCurrentAccess())
        assertNull(f.record?.rememberedToken)
    }

    @Test fun logoutRevokesAndForgetDeletesSavedCertificateAndSession() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        repository.pair(f.first)
        repository.signIn("owner", "fixture password", true)
        val id = (repository.state.value as AuthState.SignedIn).session.id
        assertTrue(repository.signOut(id).success)
        assertEquals("auth/logout", f.calls.last())
        assertNull(f.record?.rememberedToken)
        assertFalse(repository.hasCurrentAccess())

        repository.signIn("owner", "fixture password", true)
        assertTrue(repository.forget().success)
        assertNull(f.record)
        assertNull(repository.connection.value)
        assertTrue(repository.state.value is AuthState.Unpaired)
        assertFalse(repository.hasCurrentAccess())
    }

    @Test fun offlineLogoutClearsRememberedSessionLocally() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        repository.pair(f.first)
        repository.signIn("owner", "fixture password", true)
        val id = (repository.state.value as AuthState.SignedIn).session.id
        f.offline = true
        assertTrue(repository.signOut(id).success)
        assertNull(f.record?.rememberedToken)
        assertTrue(repository.state.value is AuthState.ConnectionLost)
        assertFalse(repository.hasCurrentAccess())
    }

    @Test fun changingServerRequiresSuccessfulVerificationAndRevokesOldToken() = runBlocking {
        val f = Fixture()
        val repository = f.repository()
        repository.pair(f.first)
        repository.signIn("owner", "fixture password", true)
        repository.beginChecking()
        f.rejectCa = true
        assertFalse(repository.pair(f.second).success)
        assertEquals(f.first, f.record?.connection?.pairing)
        assertEquals(f.bearer, f.record?.rememberedToken)
        assertFalse(repository.hasCurrentAccess())

        f.rejectCa = false
        f.calls.clear()
        assertTrue(repository.pair(f.second).success)
        assertEquals(listOf("health", "tls/ca", "auth/logout"), f.calls)
        assertEquals(f.second, f.record?.connection?.pairing)
        assertNull(f.record?.rememberedToken)
        assertTrue(repository.state.value is AuthState.SignedOut)
    }

    @Test fun switchingNetworkReplacesBothInventorySelectionAndHistory() = runBlocking {
        val f = Fixture()
        val repo = f.repository()
        assertTrue(repo.pair(f.first).success)
        assertTrue(repo.signIn("owner", "fixture password", true).success)
        val id = (repo.state.value as AuthState.SignedIn).session.id
        val requests = MutableStateFlow(MonitorRange.Minute to "")
        val metrics = ServerMetrics(repo).forSession(id, f.first)
        val job = launch { metrics.observeNetwork(requests) }
        try {
            withTimeout(5000) {
                for ((name, index) in listOf("" to 7, "overlay" to 8)) {
                    requests.value = MonitorRange.Minute to name
                    val state = metrics.network.first { it.selected?.index == index && it.history.isNotEmpty() }
                    assertEquals(index.toDouble(), state.history.single().download)
                }
                requests.value = MonitorRange.Minute to "removed"
                val missing = metrics.network.first { it.error != null }
                assertNull(missing.selected)
                assertTrue(missing.history.isEmpty())
            }
        } finally {
            job.cancelAndJoin()
        }
        assertNull(metrics.network.value.selected)
        assertEquals(2, metrics.network.value.interfaces.size)
        assertEquals(1, f.calls.count { it == "metrics/network" })
    }

    @Test fun slowNetworkReturnKeepsBothInventoryAndHistory() = runBlocking {
        val f = Fixture()
        val repo = f.repository()
        assertTrue(repo.pair(f.first).success)
        assertTrue(repo.signIn("owner", "fixture password", true).success)
        val id = (repo.state.value as AuthState.SignedIn).session.id
        f.calls.clear()
        f.duringRequest = { if (it.startsWith("metrics/")) Thread.sleep(80) }
        val requests = MutableStateFlow(MonitorRange.Minute to "")
        val metrics = ServerMetrics(repo).forSession(id, f.first)
        val elapsed = mutableListOf<Long>()
        repeat(11) {
            val start = System.nanoTime()
            val job = launch { metrics.observeNetwork(requests) }
            withTimeout(5000) { metrics.network.first { it.history.isNotEmpty() } }
            elapsed += (System.nanoTime() - start) / 1_000_000L
            job.cancelAndJoin()
        }
        assertEquals(2, f.calls.size)
        println("Cached 80 ms fixture: cold=${elapsed.first()}ms, ten returns=${elapsed.drop(1).sum()}ms, zero return requests")
    }

    @Test fun metricRequestsAreSessionBoundAndFailClosed() = runBlocking {
        for (endpoint in MetricEndpoint.entries) {
            val f = Fixture()
            val repo = f.repository()
            assertTrue(repo.pair(f.first).success)
            assertTrue(runCatching { repo.metricRequest("not signed in", endpoint) }.isFailure)
            assertTrue(repo.signIn("owner", "fixture password", true).success)
            val id = (repo.state.value as AuthState.SignedIn).session.id
            assertTrue(runCatching { repo.metricRequest("wrong session", endpoint) }.isFailure)
            repo.metricRequest(id, endpoint)
            val index = if (endpoint == MetricEndpoint.Network) 7 else null
            val device = "0123456789abcdef0123456789abcdef".takeIf { endpoint == MetricEndpoint.Storage }
            if (device != null) assertTrue(runCatching {
                repo.metricRequest(id, endpoint, MonitorRange.Day, deviceId = "/dev/sda")
            }.isFailure)
            repo.metricRequest(id, endpoint, MonitorRange.Day, index, device)
            val suffix = device?.let { "&id=$it" } ?: index?.let { "&interface=$it" }.orEmpty()
            assertEquals(listOf(endpoint.path, "${endpoint.path}/history?range=24h$suffix"), f.calls.takeLast(2))
            f.offline = true
            assertTrue(runCatching { repo.metricRequest(id, endpoint) }.isFailure)
            assertTrue(repo.state.value is AuthState.ConnectionLost)
            assertFalse(repo.hasCurrentAccess())
            assertEquals(id, repo.cachedSessionId())
            f.offline = false
            val restored = repo.refresh() as AuthState.SignedIn
            f.invalidSession = true
            assertTrue(runCatching { repo.metricRequest(restored.session.id, endpoint) }.isFailure)
            assertTrue(repo.state.value is AuthState.SignedOut)
            assertNull(f.record?.rememberedToken)
            assertNull(repo.cachedSessionId())
        }
    }

    @Test fun fileRequestsReuseVerifiedSessionAndRecoverAfterDisconnection() = runBlocking {
        val fixture = Fixture()
        val repo = fixture.repository()
        assertTrue(repo.pair(fixture.first).success)
        assertTrue(repo.signIn("owner", "fixture password", true).success)
        val id = (repo.state.value as AuthState.SignedIn).session.id
        assertTrue(runCatching { repo.fileRequest("wrong session", "files/locations", null) }.isFailure)
        assertTrue(runCatching { repo.fileRequest(id, "auth/me", null) }.isFailure)
        assertEquals(0, repo.fileRequest(id, "files/locations", null).getJSONArray("locations").length())
        val conflict = runCatching {
            repo.fileRequest(id, "files/mkdir", JSONObject().put("name", "Example"))
        }.exceptionOrNull() as LiveFilesFailure
        assertEquals("already_exists", conflict.code)
        assertTrue(repo.hasCurrentAccess())
        fixture.offline = true
        val offline = runCatching { repo.fileRequest(id, "files/locations", null) }.exceptionOrNull() as LiveFilesFailure
        assertEquals("disconnected", offline.code)
        assertTrue(repo.state.value is AuthState.ConnectionLost)
        assertEquals(id, repo.cachedSessionId())
        fixture.offline = false
        val restored = repo.refresh() as AuthState.SignedIn
        assertEquals(0, repo.fileRequest(restored.session.id, "files/locations", null).getJSONArray("locations").length())
    }

    @Test fun slowMetricDoesNotBlockOtherReadsOrLogoutAndItsResultIsDiscarded() = runBlocking {
        val f = Fixture()
        val repo = f.repository()
        assertTrue(repo.pair(f.first).success)
        assertTrue(repo.signIn("owner", "fixture password", true).success)
        val id = (repo.state.value as AuthState.SignedIn).session.id
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.duringRequest = { path ->
            if (path == MetricEndpoint.Cpu.path) {
                started.countDown()
                check(release.await(8, SECONDS))
            }
        }
        val slow = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { repo.metricRequest(id, MetricEndpoint.Cpu) } }
        try {
            assertTrue(started.await(4, SECONDS))
            withTimeout(4_000) {
                repo.metricRequest(id, MetricEndpoint.Memory)
                assertTrue(repo.signOut(id).success)
            }
            assertNull(repo.cachedSessionId())
        } finally {
            release.countDown()
        }
        assertTrue(slow.await().isFailure)
    }

    @Test fun cacheScopeSurvivesReverificationAndHidesOnUnclassifiedFailureOrExpiry() = runBlocking {
        val f = Fixture()
        val repo = f.repository()
        assertTrue(repo.pair(f.first).success)
        assertTrue(repo.signIn("owner", "fixture password", true).success)
        val id = (repo.state.value as AuthState.SignedIn).session.id
        val vaultWrites = f.vaultWrites
        repo.beginChecking()
        assertFalse(repo.hasCurrentAccess())
        assertEquals(id, repo.cachedSessionId())
        assertEquals(id, (repo.refresh() as AuthState.SignedIn).session.id)
        assertEquals(vaultWrites, f.vaultWrites)
        f.duringRequest = { throw ApiFailure(0, "Certificate validation failed") }
        assertTrue(repo.refresh() is AuthState.ConnectionLost)
        assertNull(repo.cachedSessionId())
        repo.networkChanged()
        assertNull(repo.cachedSessionId())
        f.duringRequest = {}
        assertEquals(id, (repo.refresh() as AuthState.SignedIn).session.id)
        f.time += 3_600_000
        assertNull(repo.cachedSessionId())
    }
}
