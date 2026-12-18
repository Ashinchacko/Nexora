package io.nexora.mock.transport

import android.content.Context
import java.io.IOException
import java.net.ProtocolException
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject

internal fun interface Wire {
    suspend fun send(request: Request): Reply
}

// Never generate toString() for objects containing credentials or raw responses.
internal class Request(val method: String, val path: String, val body: String? = null, val token: String? = null)
internal class Reply(val status: Int, val body: String, val retryAfterSeconds: Long? = null)

internal interface Vault {
    fun read(): String?
    fun write(value: String)
    fun clear()
}

internal data class AdminSession(
    val id: String, val serverId: UUID, val issued: Instant, val expires: Instant,
    val adminId: String, val username: String, val displayName: String
)

internal enum class Failure {
    TLS, WRONG_SERVER, INCOMPATIBLE, INVALID_CREDENTIALS, SIGN_IN_REQUIRED,
    LOCAL_ACTION, FORBIDDEN, RATE_LIMITED, UNAVAILABLE, INVALID_RESPONSE, STORAGE, RESOURCE_NOT_FOUND, INVALID_REQUEST
}

internal class SessionFailure(val reason: Failure, val retryAfterSeconds: Long? = null) :
    Exception(reason.name)

private const val SESSION = "/api/v1/session"
private const val INFO = "/api/info"
private fun fail(reason: Failure): Nothing = throw SessionFailure(reason)

private inline fun <T> parse(block: () -> T): T = try {
    block()
} catch (_: JSONException) {
    fail(Failure.INVALID_RESPONSE)
} catch (_: IllegalArgumentException) {
    fail(Failure.INVALID_RESPONSE)
} catch (_: java.time.DateTimeException) {
    fail(Failure.INVALID_RESPONSE)
}

private fun JSONObject.field(key: String): String =
    (get(key) as? String)?.takeIf { it.isNotBlank() } ?: fail(Failure.INVALID_RESPONSE)

private fun JSONObject.identity(): UUID {
    val raw = field("server_id")
    return UUID.fromString(raw).also { require(it.toString().equals(raw, true)) }
}

private fun JSONObject.utc(key: String): Instant =
    Instant.parse(field(key).also { require(it.endsWith("Z")) })

private fun JSONObject.metadata(expected: UUID): AdminSession {
    val server = identity()
    if (server != expected) fail(Failure.WRONG_SERVER)
    val admin = getJSONObject("administrator")
    val issued = utc("issued_at")
    val expires = utc("expires_at")
    require(expires > issued && expires <= issued.plusSeconds(1800))
    return AdminSession(field("id"), server, issued, expires,
        admin.field("id"), admin.field("username"), admin.field("display_name"))
}

private fun JSONObject.bearer(): String {
    require(field("token_type") == "Bearer")
    return field("access_token").also { token ->
        require(token.length <= 4096 && token.all { it.code in 33..126 })
    }
}

/** One instance per paired profile. Cancel the owning scope and invalidate on profile changes. */
internal class SessionClient internal constructor(
    private val wire: Wire,
    private val serverId: UUID,
    private val vault: Vault,
    private val now: () -> Instant = Instant::now,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    val profile: String = "test"
) {
    companion object {
        fun paired(context: Context, profile: String, origin: String, expected: UUID,
                   ca: X509Certificate? = null, fingerprint: String? = null): SessionClient {
            require(profile.isNotBlank())
            val https = HttpsTransport(origin, ca, fingerprint)
            return SessionClient(https, expected, AndroidVault(context, profile, https.origin, expected.toString()), profile = profile)
        }
    }

    private val lock = Any()
    private val epoch = MutableStateFlow(0L)
    val generations = epoch.asStateFlow()
    private var generation: Long
        get() = epoch.value
        set(value) { epoch.value = value }
    private var retryAt: Instant? = null

    fun invalidate() { synchronized(lock) { generation++ } }

    private fun checkGeneration(ticket: Long) {
        if (generation != ticket) throw CancellationException("Session superseded")
    }

    private inline fun <T> local(ticket: Long, block: () -> T): T = synchronized(lock) {
        checkGeneration(ticket)
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fail(Failure.STORAGE)
        }
    }

    private suspend fun exchange(
        ticket: Long, request: Request, success: Int, expires: Instant? = null
    ): Reply {
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                checkGeneration(ticket)
                retryAt?.let {
                    val left = java.time.Duration.between(now(), it)
                    if (!left.isNegative && !left.isZero)
                        throw SessionFailure(Failure.RATE_LIMITED, left.seconds + if (left.nano > 0) 1 else 0)
                }
            }
            if (expires != null && expires <= now()) {
                local(ticket) { vault.clear(); generation++ }
                fail(Failure.SIGN_IN_REQUIRED)
            }
            val reply = try {
                wire.send(request)
            } catch (_: SSLException) {
                fail(Failure.TLS)
            } catch (_: ProtocolException) {
                fail(Failure.INVALID_RESPONSE)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            }
            currentCoroutineContext().ensureActive()
            synchronized(lock) { checkGeneration(ticket) }
            if (reply == null || reply.status == 503) {
                if (request.method != "GET" || retries >= 2) fail(Failure.UNAVAILABLE)
                pause(250L shl retries++)
                continue
            }
            if (reply.status == success) return reply
            if (reply.status == 429) {
                val seconds = reply.retryAfterSeconds?.takeIf { it in 0..31536000000L }
                    ?: fail(Failure.INVALID_RESPONSE)
                synchronized(lock) {
                    checkGeneration(ticket)
                    retryAt = now().plusSeconds(seconds)
                }
                throw SessionFailure(Failure.RATE_LIMITED, seconds)
            }
            if (reply.status == 401 && request.token != null) {
                local(ticket) { vault.clear(); generation++ }
                fail(Failure.SIGN_IN_REQUIRED)
            }
            val code = parse { JSONObject(reply.body).getJSONObject("error").field("code") }
            fail(when (reply.status to code) {
                400 to "INVALID_REQUEST" -> Failure.INVALID_REQUEST
                404 to "RESOURCE_NOT_FOUND" -> Failure.RESOURCE_NOT_FOUND
                401 to "INVALID_CREDENTIALS" -> Failure.INVALID_CREDENTIALS
                403 to "ACCOUNT_REQUIRES_LOCAL_ACTION" -> Failure.LOCAL_ACTION
                403 to "FORBIDDEN" -> Failure.FORBIDDEN
                404 to "UNSUPPORTED_API_VERSION" -> Failure.INCOMPATIBLE
                else -> Failure.INVALID_RESPONSE
            })
        }
    }

    private suspend fun verify(ticket: Long) {
        val info = exchange(ticket, Request("GET", INFO), 200)
        parse {
            val json = JSONObject(info.body)
            if (json.identity() != serverId) fail(Failure.WRONG_SERVER)
            val versions = json.getJSONArray("api_versions")
            if ((0 until versions.length()).none { versions.get(it) == 1 })
                fail(Failure.INCOMPATIBLE)
        }
    }

    suspend fun connect() = withContext(Dispatchers.IO) { verify(synchronized(lock) { generation }) }

    suspend fun signIn(username: String, password: String): AdminSession = withContext(Dispatchers.IO) {
        require(username.isNotBlank() && password.isNotEmpty())
        val ticket = synchronized(lock) { ++generation }
        local(ticket) { vault.clear() }
        verify(ticket)
        val body = JSONObject().put("username", username).put("password", password).toString()
        val reply = exchange(ticket, Request("POST", SESSION, body), 201)
        val json = parse { JSONObject(reply.body) }
        val session = parse {
            json.bearer()
            json.getJSONObject("session").metadata(serverId).also { require(it.username == username) }
        }
        if (session.expires <= now()) fail(Failure.SIGN_IN_REQUIRED)
        currentCoroutineContext().ensureActive()
        val record = JSONObject()
            .put("token_type", "Bearer")
            .put("access_token", json.bearer())
            .put("session", json.getJSONObject("session"))
        local(ticket) { vault.write(record.toString()) }
        session
    }

    suspend fun current(): AdminSession = validated(generations.value).first

    private suspend fun validated(ticket: Long): Pair<AdminSession, String> = withContext(Dispatchers.IO) {
        val raw = local(ticket) { vault.read() } ?: fail(Failure.SIGN_IN_REQUIRED)
        val (session, token) = parse {
            val json = JSONObject(raw)
            json.getJSONObject("session").metadata(serverId) to json.bearer()
        }
        if (session.expires <= now()) {
            local(ticket) { vault.clear() }
            fail(Failure.SIGN_IN_REQUIRED)
        }
        verify(ticket)
        val reply = exchange(ticket, Request("GET", SESSION, token = token), 200, session.expires)
        val checked = parse { JSONObject(reply.body).getJSONObject("session").metadata(serverId) }
        if (checked.id != session.id || checked.adminId != session.adminId ||
            checked.issued != session.issued || checked.expires != session.expires || checked.expires <= now()) {
            local(ticket) { vault.clear() }
            fail(Failure.SIGN_IN_REQUIRED)
        }
        synchronized(lock) { checkGeneration(ticket) }
        checked to token
    }

    /** Revalidate this exact login before reading. The bearer never enters telemetry state. */
    suspend fun readTelemetry(ticket: Long, expected: AdminSession?, path: String): Pair<AdminSession, String> {
        require(path == "/api/v1/capabilities" || path == "/api/v1/metrics/latest" ||
            path.startsWith("/api/v1/metrics/history?"))
        val (session, token) = validated(ticket)
        if (expected != null && (expected.id != session.id || expected.adminId != session.adminId ||
                expected.serverId != session.serverId || expected.issued != session.issued)) {
            fail(Failure.SIGN_IN_REQUIRED)
        }
        val result = exchange(ticket, Request("GET", path, token = token), 200, session.expires)
        if (now() >= session.expires) fail(Failure.SIGN_IN_REQUIRED)
        parse { if (JSONObject(result.body).identity() != serverId) fail(Failure.WRONG_SERVER) }
        synchronized(lock) { checkGeneration(ticket) }
        return session to result.body
    }

    /** Clear locally before any network operation. Only a 204 confirms remote revocation. */
    suspend fun signOut(): Boolean {
        val (ticket, raw) = withContext(NonCancellable + Dispatchers.IO) {
            synchronized(lock) {
                val ticket = ++generation
                ticket to local(ticket) { try { vault.read() } finally { vault.clear() } }
            }
        }
        if (raw == null) return false
        val token = parse { JSONObject(raw).bearer() }
        verify(ticket)
        val reply = exchange(ticket, Request("DELETE", SESSION, token = token), 204)
        if (reply.body.isNotEmpty()) fail(Failure.INVALID_RESPONSE)
        return true
    }
}
