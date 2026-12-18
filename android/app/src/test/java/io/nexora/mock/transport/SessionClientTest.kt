package io.nexora.mock.transport

import java.io.IOException
import java.time.Instant
import java.util.UUID
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionClientTest {
    private val fixtures = JSONArray(checkNotNull(javaClass.getResourceAsStream("/t7/sessions.json"))
        .bufferedReader().use { it.readText() })
    private val id = UUID.fromString("00000000-0000-4000-8000-000000000001")
    private var time = Instant.parse("2030-01-01T12:00:00Z")
    private val waits = mutableListOf<Long>()
    private val requests = mutableListOf<Request>()
    private var saved: String? = null
    private val vault = object : Vault {
        override fun read() = saved
        override fun write(value: String) { saved = value }
        override fun clear() { saved = null }
    }

    private fun fixture(name: String): JSONObject = (0 until fixtures.length())
        .map { fixtures.getJSONObject(it) }.single { it.getString("id") == name }

    private fun response(name: String): Reply {
        val r = fixture(name).getJSONObject("response")
        return Reply(r.getInt("status"), r.optJSONObject("body")?.toString().orEmpty(),
            r.getJSONObject("headers").optString("Retry-After").toLongOrNull())
    }

    private fun client(send: suspend (Request) -> Reply) = SessionClient(
        Wire { requests.add(it); send(it) }, id, vault, { time }, { waits.add(it) }
    )

    private fun script(vararg names: String): SessionClient {
        val sequence = names.iterator()
        return client { request ->
            val name = sequence.next()
            val expected = fixture(name).getJSONObject("request")
            assertEquals(expected.getString("target"), request.path)
            assertEquals(expected.getString("method"), request.method)
            assertEquals(expected.getJSONObject("headers").has("Authorization"), request.token != null)
            if (request.method == "POST") {
                val body = JSONObject(request.body!!)
                assertEquals("fixture-admin", body.getString("username"))
                assertEquals("<fixture-password>", body.getString("password"))
            }
            response(name)
        }
    }

    private suspend fun SessionClient.login() = signIn("fixture-admin", "<fixture-password>")

    private suspend fun expect(reason: Failure, block: suspend () -> Unit): SessionFailure {
        try { block() } catch (error: SessionFailure) {
            assertEquals(reason, error.reason)
            return error
        }
        error("Expected $reason")
    }

    @Test fun loginRestoreAndRevoke() = runBlocking {
        val first = script(INFO, "sign_in").login()
        assertEquals("fixture-admin-1", first.adminId)
        assertFalse(saved!!.contains("<fixture-password>"))
        val restored = script(INFO, "session_active", INFO, "sign_out")
        assertEquals(first, restored.current())
        assertTrue(restored.signOut())
        assertNull(saved)
        assertEquals("<fixture-bearer>", requests.last().token)
        assertFalse(restored.signOut())
    }

    @Test fun incompatibleApiAndChangedIdentityStopBeforePassword() = runBlocking {
        expect(Failure.INCOMPATIBLE) { script("discovery_unsupported_major").login() }
        val wrong = response(INFO).body.replace(id.toString(), UUID.randomUUID().toString())
        expect(Failure.WRONG_SERVER) { client { Reply(200, wrong) }.login() }
        assertTrue(requests.all { it.body == null && it.token == null })
    }

    @Test fun invalidCredentialsAndLocalActionNeverPersist() = runBlocking {
        expect(Failure.INVALID_CREDENTIALS) { script(INFO, "invalid_credentials").login() }
        expect(Failure.LOCAL_ACTION) {
            client { if (it.body == null) response(INFO) else
                Reply(403, """{"error":{"code":"ACCOUNT_REQUIRES_LOCAL_ACTION"}}""") }.login()
        }
        assertNull(saved)
    }

    @Test fun untrustedCertificateIsTerminal() = runBlocking {
        expect(Failure.TLS) { client { throw SSLHandshakeException("untrusted") }.login() }
        assertEquals(1, requests.size)
        assertNull(requests.single().body)
    }

    @Test fun throttleHonorsRetryAfterWithoutReplayingPassword() = runBlocking {
        val c = script(INFO, "sign_in_rate_limited", INFO, "sign_in")
        assertEquals(30L, expect(Failure.RATE_LIMITED) { c.login() }.retryAfterSeconds)
        time = time.plusSeconds(29)
        assertEquals(1L, expect(Failure.RATE_LIMITED) { c.login() }.retryAfterSeconds)
        assertEquals(2, requests.size)
        time = time.plusSeconds(1)
        assertEquals(id, c.login().serverId)
    }

    @Test fun onlySafeReadsRetryWithBoundedDelay() = runBlocking {
        expect(Failure.UNAVAILABLE) { client { Reply(503, "") }.connect() }
        assertEquals(listOf(250L, 500L), waits)
        expect(Failure.UNAVAILABLE) {
            client { if (it.body == null) response(INFO) else throw IOException() }.login()
        }
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test fun expiryClearsBeforeNetworkAndRemoteRejectionAlsoClears() = runBlocking {
        val c = script(INFO, "sign_in", INFO, "sign_in", INFO, "session_expired")
        val initial = time
        time = c.login().expires
        expect(Failure.SIGN_IN_REQUIRED) { c.current() }
        assertEquals(2, requests.size)
        assertNull(saved)
        time = initial
        c.login()
        expect(Failure.SIGN_IN_REQUIRED) { c.current() }
        assertNull(saved)
    }

    @Test fun logoutClearsBeforeNetworkEvenIfUnreachable() = runBlocking {
        script(INFO, "sign_in").login()
        expect(Failure.UNAVAILABLE) { client { assertNull(saved); throw IOException() }.signOut() }
        assertNull(saved)
    }

    @Test fun revokedTokenCanBeDeletedIdempotently() = runBlocking {
        script(INFO, "sign_in").login()
        assertTrue(script(INFO, "sign_out_already_revoked").signOut())
        assertNull(saved)
    }

    @Test fun sessionSubstitutionIsRejected() = runBlocking {
        script(INFO, "sign_in").login()
        val other = response("session_active").body.replace("fixture-admin-1", "other")
        expect(Failure.SIGN_IN_REQUIRED) {
            client { if (it.token == null) response(INFO) else Reply(200, other) }.current()
        }
        assertNull(saved)
    }

    @Test fun cancelledAndSupersededSignInsCannotRestoreSecrets() = runBlocking {
        for (switch in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val c = client {
                if (it.body == null) response(INFO) else {
                    started.complete(Unit)
                    release.await()
                    response("sign_in")
                }
            }
            val login = async { c.login() }
            withTimeout(5000) { started.await() }
            if (switch) c.invalidate() else login.cancel()
            release.complete(Unit)
            login.join()
            assertTrue(login.isCancelled)
            assertNull(saved)
        }
    }

    @Test fun expiredDuringDiscoveryDoesNotSendBearer() = runBlocking {
        val expiry = script(INFO, "sign_in").login().expires
        val c = client {
            assertNull(it.token)
            time = expiry
            response(INFO)
        }
        expect(Failure.SIGN_IN_REQUIRED) { c.current() }
        assertNull(saved)
    }

    @Test fun protocolFailureNeverRetries() = runBlocking {
        expect(Failure.INVALID_RESPONSE) {
            client { throw java.net.ProtocolException() }.login()
        }
        assertEquals(1, requests.size)
        assertTrue(waits.isEmpty())
    }

    private companion object { const val INFO = "discovery_supported" }
}
