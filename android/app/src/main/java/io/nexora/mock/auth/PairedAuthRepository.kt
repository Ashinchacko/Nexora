package io.nexora.mock.auth

import android.content.Context
import io.nexora.mock.monitoring.MonitorRange
import io.nexora.mock.files.live.LiveFilesFailure
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.security.cert.CertificateException
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class MetricEndpoint(val path: String) { Cpu("metrics/cpu"), Memory("metrics/memory"), Network("metrics/network"), Storage("storage/devices") }

internal data class PairedServer(
    val name: String, val platform: String,
    val hostname: String? = null, val uptimeSeconds: Long? = null,
    val observedNanos: Long = System.nanoTime(),
)

internal data class PairedConnection(
    val pairing: Pairing,
    val ca: String? = null,
    val server: PairedServer? = null,
    val lastVerifiedAt: Long = 0L,
)

internal data class PairedRecord(val connection: PairedConnection, val rememberedToken: String?)

internal interface PairingStorage {
    fun read(): PairedRecord?
    fun write(record: PairedRecord)
    fun clear()
}

internal class PairedAuthRepository(
    private val api: PairedTransport,
    private val vault: PairingStorage,
    private val elapsedMillis: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val deviceId: () -> String? = { null },
) : AuthRepository {
    private val mutex = Mutex()
    private val accessLock = Any()
    private val mutableState = MutableStateFlow<AuthState>(AuthState.Restoring)
    override val state = mutableState.asStateFlow()
    private val mutableConnection = MutableStateFlow<PairedConnection?>(null)
    val connection = mutableConnection.asStateFlow()

    private var generation = 0L
    private var verifiedUntil = 0L
    private var loaded = false
    private var token: String? = null
    private var remembered = false
    private var session: AuthSession? = null
    private var cachedSession: AuthSession? = null
    private var cacheDisplayAllowed = false

    fun hasCurrentAccess(): Boolean = synchronized(accessLock) {
        val signedIn = state.value as? AuthState.SignedIn
        signedIn != null && signedIn.session.expiresAt > now() && elapsedMillis() < verifiedUntil
    }

    /** Identifies telemetry for recovery only. It does not grant access to protected screens or endpoints. */
    fun cachedSessionId(): String? = synchronized(accessLock) {
        cachedSession?.takeIf { cacheDisplayAllowed && it.expiresAt > now() }?.id
    }

    fun networkChanged() {
        synchronized(accessLock) {
            if (connection.value == null) return
            generation++
            verifiedUntil = 0
            mutableState.value = AuthState.ConnectionLost("The NetBird connection changed. Retry to verify the server.")
        }
    }

    fun beginChecking() {
        synchronized(accessLock) {
            if (connection.value == null || state.value is AuthState.Restoring) return
            generation++
            verifiedUntil = 0
            mutableState.value = AuthState.Restoring
        }
    }

    suspend fun pair(candidate: Pairing): AuthResult = serialized {
        val epoch = currentGeneration()
        try {
            load()
        } catch (_: Exception) {
            // An explicit pairing can replace an unreadable local record.
        }
        val previous = connection.value
        val currentToken = token
        try {
            val verified = verifyHealth(PairedConnection(candidate))
            requireCurrent(epoch)
            vault.write(PairedRecord(verified, null))
            clearCachedSession()
            token = null
            remembered = false
            session = null
            mutableConnection.value = verified
            if (previous?.ca != null && currentToken != null) revoke(previous, currentToken)
            grant(epoch, AuthState.SignedOut())
            AuthResult(true, "")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AuthResult(false, message(failure))
        }
    }

    suspend fun verifyInvitation(candidate: Pairing): AuthResult = serialized {
        try {
            verifyHealth(PairedConnection(candidate))
            AuthResult(true, "")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AuthResult(false, message(failure))
        }
    }

    suspend fun enroll(invitation: ScannedPairing, password: String, deviceName: String, remember: Boolean): AuthResult =
        serialized {
            val epoch = currentGeneration()
            val invite = invitation.enrollmentToken
            if (invite == null || !Pairing.isEnrollmentToken(invite) ||
                password.codePointCount(0, password.length) < 15 || password.toByteArray().size > 512 ||
                deviceName.isBlank() || deviceName.toByteArray().size > 64 || deviceName.any(Char::isISOControl)) {
                return@serialized AuthResult(false, "Check the invitation and account details.")
            }
            try {
                load()
                val previous = connection.value
                val previousToken = token
                val verified = verifyHealth(PairedConnection(invitation.pairing))
                requireCurrent(epoch)
                val account = api.request(verified, "auth/enroll", payload = JSONObject()
                    .put("token", invite).put("password", password).put("device_name", deviceName).apply {
                        deviceId()?.let { put("device_id", it) }
                    })
                val issued = account.getString("token").also { require(tokenPattern.matches(it)) }
                try {
                    val active = asSession(account, remember).copy(id = UUID.randomUUID().toString())
                    val updated = verified.copy(server = identity(verified, issued))
                    requireCurrent(epoch)
                    vault.write(PairedRecord(updated, issued.takeIf { remember }))
                    mutableConnection.value = updated
                    token = issued
                    remembered = remember
                    enter(epoch, active)
                    if (previous?.ca != null && previousToken != null) revoke(previous, previousToken)
                } catch (failure: Exception) {
                    revoke(verified, issued)
                    if (token == issued) clearSession(verified)
                    throw failure
                }
                AuthResult(true, "")
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                AuthResult(false, message(failure))
            }
        }

    override suspend fun refresh(): AuthState = serialized {
        val epoch = currentGeneration()
        try {
            load()
            val stored = connection.value ?: return@serialized publish(AuthState.Unpaired())
            val hadActiveSession = state.value is AuthState.SignedIn && token != null && stored.ca != null
            var verified = if (hadActiveSession) stored else verifyHealth(stored)
            requireCurrent(epoch)
            val current = token
            if (current == null) {
                saveVerified(verified)
                val existingReason = (state.value as? AuthState.SignedOut)?.reason
                grant(epoch, AuthState.SignedOut(existingReason))
            } else {
                try {
                    val account = api.request(verified, "auth/me", current)
                    val active = asSession(account, remembered)
                    verified = verified.copy(lastVerifiedAt = now())
                    verified = verified.copy(server = identity(verified, current))
                    requireCurrent(epoch)
                    saveVerified(verified)
                    enter(epoch, active)
                } catch (failure: ApiFailure) {
                    if (failure.status != 401) throw failure
                    clearSession(verified)
                    grant(epoch, AuthState.SignedOut(failure.message))
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (connection.value == null) publish(AuthState.Unpaired(message(failure)))
            else loseAccess(epoch, message(failure), (failure as? ApiFailure)?.connectivityFailure == true)
        }
        state.value
    }

    override suspend fun signIn(username: String, password: String, remember: Boolean): AuthResult = serialized {
        val stored = connection.value
        if (stored == null || state.value !is AuthState.SignedOut || token != null) {
            return@serialized AuthResult(false, "Verify the paired server before signing in.")
        }
        if (username.trim().length !in 3..32 || password.toByteArray().size !in 1..512) {
            return@serialized AuthResult(false, "Check the administrator username and password.")
        }
        val epoch = currentGeneration()
        try {
            val verified = verifyHealth(stored)
            requireCurrent(epoch)
            val credentials = JSONObject().put("username", username.trim()).put("password", password)
            val device = deviceId()
            val account = if (device == null) api.request(verified, "auth/login", payload = credentials) else {
                credentials.put("device_id", device).put("device_name", "Android phone")
                try {
                    api.request(verified, "auth/login", payload = credentials)
                } catch (failure: ApiFailure) {
                    // Older helpers reject unknown fields before checking a password.
                    if (failure.status != 400 || failure.code != "invalid_request") throw failure
                    credentials.remove("device_id")
                    credentials.remove("device_name")
                    api.request(verified, "auth/login", payload = credentials)
                }
            }
            val issued = account.getString("token").also { require(tokenPattern.matches(it)) }
            try {
                val active = asSession(account, remember)
                val identity = identity(verified, issued)
                val updated = verified.copy(server = identity)
                requireCurrent(epoch)
                vault.write(PairedRecord(updated, issued.takeIf { remember }))
                mutableConnection.value = updated
                token = issued
                remembered = remember
                enter(epoch, active)
            } catch (failure: Exception) {
                revoke(verified, issued)
                if (token == issued) clearSession(verified)
                throw failure
            }
            AuthResult(true, "")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (failure !is ApiFailure || failure.status !in setOf(401, 429) && failure.code != "device_revoked") {
                loseAccess(epoch, message(failure))
            }
            AuthResult(false, message(failure))
        }
    }

    override suspend fun signOut(sessionId: String): AuthResult = serialized {
        val stored = connection.value ?: return@serialized AuthResult(false, "No paired server.")
        if (sessionId.isNotEmpty() && session?.id != sessionId) {
            return@serialized AuthResult(false, "The session has already changed.")
        }
        val current = token
        val epoch = currentGeneration()
        clearCachedSession()
        publish(AuthState.Restoring)
        try {
            clearSession(stored)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            publish(AuthState.Unpaired(message(failure)))
            return@serialized AuthResult(false, message(failure))
        }
        val revoked = current == null || revoke(stored, current)
        if (revoked) grant(epoch, AuthState.SignedOut())
        else loseAccess(epoch, "Signed out on this phone. The server session expires automatically.")
        AuthResult(true, "")
    }

    suspend fun forget(): AuthResult = serialized {
        val old = connection.value
        val current = token
        clearCachedSession()
        publish(AuthState.Restoring)
        try {
            vault.clear()
            mutableConnection.value = null
            token = null
            session = null
            remembered = false
            loaded = true
            if (old?.ca != null && current != null) revoke(old, current)
            publish(AuthState.Unpaired())
            AuthResult(true, "")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            publish(AuthState.ConnectionLost(message(failure)))
            AuthResult(false, message(failure))
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        vault.read()?.let {
            mutableConnection.value = it.connection
            token = it.rememberedToken
            remembered = token != null
        }
    }

    /** Keep the bearer private. The caller can only select a predefined metric. */
    suspend fun metricRequest(
        sessionId: String, endpoint: MetricEndpoint, range: MonitorRange? = null, interfaceIndex: Int? = null,
        deviceId: String? = null, end: Instant? = null, since: Instant? = null,
    ): JSONObject {
        require(range != null || (end == null && since == null))
        require(end == null || since == null)
        require((endpoint == MetricEndpoint.Network && range != null) == (interfaceIndex != null))
        require(interfaceIndex == null || interfaceIndex > 0)
        require((endpoint == MetricEndpoint.Storage && range != null) == (deviceId != null))
        require(deviceId == null || io.nexora.mock.storageId.matches(deviceId))
        val path = if (range == null) endpoint.path else buildString {
            append("${endpoint.path}/history?range=${range.label}")
            if (deviceId != null) append("&id=$deviceId")
            if (interfaceIndex != null) append("&interface=$interfaceIndex")
            if (end != null) {
                append("&from=${end.minusSeconds(range.seconds).toEpochMilli()}")
                append("&to=${end.toEpochMilli()}")
            }
            if (since != null) append("&since=${since.toEpochMilli()}")
        }
        return protectedRequest(sessionId, path)
    }

    suspend fun powerStatus(sessionId: String): JSONObject = protectedRequest(sessionId, "power/status")

    suspend fun saveSshTarget(sessionId: String, target: SshTarget): AuthResult = serialized {
        if (!hasCurrentAccess() || session?.id != sessionId) {
            return@serialized AuthResult(false, "Verify your Nexora session before changing SSH settings.")
        }
        val stored = checkNotNull(connection.value)
        val updated = stored.copy(pairing = stored.pairing.withSsh(target))
        try {
            vault.write(PairedRecord(updated, token.takeIf { remembered }))
            mutableConnection.value = updated
            AuthResult(true, "")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AuthResult(false, message(failure))
        }
    }

    suspend fun requestPower(sessionId: String, action: String, id: String): JSONObject {
        require(action == "reboot" || action == "shutdown")
        require(id.matches(Regex("[a-f0-9]{32}")))
        return protectedRequest(sessionId, "power/$action", JSONObject().put("request_id", id))
    }


    suspend fun systemBackup(sessionId: String): JSONObject = protectedRequest(sessionId, "backup")

    suspend fun systemUpdates(sessionId: String, refresh: Boolean): JSONObject =
        if (refresh) protectedRequest(sessionId, "updates/check", JSONObject())
        else protectedRequest(sessionId, "updates")

    suspend fun driveProtection(sessionId: String): JSONObject = protectedRequest(sessionId, "drive-protection")

    suspend fun serviceInventory(sessionId: String): JSONObject = protectedRequest(sessionId, "services")

    suspend fun serviceAction(sessionId: String, id: String, action: String) {
        require(Regex("[A-Za-z0-9_:][A-Za-z0-9_:.@-]{0,246}\\.service").matches(id))
        require(action in setOf("start", "stop", "restart", "reload"))
        protectedRequest(sessionId, "services/$id/actions", JSONObject().put("action", action))
    }

    suspend fun fileRequest(sessionId: String, path: String, payload: JSONObject?): JSONObject {
        val route = path.substringBefore('?')
        require(when (route) {
            "files/locations" -> path == route && payload == null
            "files/list", "files/info" -> path != route && payload == null
            "files/mkdir", "files/rename" -> path == route && payload != null
            else -> false
        })
        return try {
            protectedRequest(sessionId, path, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            throw LiveFilesFailure("disconnected", "Files is disconnected. Check your NetBird connection.")
        } catch (failure: ApiFailure) {
            val code = when {
                failure.status == 0 || failure.status == 401 -> "disconnected"
                failure.status == 404 && route == "files/locations" -> "unsupported_backend"
                else -> failure.code ?: "server_error"
            }
            val message = when (code) {
                "disconnected" -> "Files is disconnected. Check your NetBird connection."
                "unsupported_backend" -> "This server does not support Files yet."
                "invalid_name" -> "Enter a valid file or folder name."
                "invalid_path", "invalid_query" -> "This file or folder path is invalid."
                "not_found" -> "This file or folder no longer exists."
                "location_unavailable" -> "This storage location is unavailable."
                "permission_denied" -> "The server denied access to this location."
                "read_only" -> "This storage location is read-only."
                "already_exists" -> "An item with that name already exists."
                "directory_changed" -> "The folder changed. Refresh it and try again."
                "directory_too_large" -> "This folder has too many entries to list."
                else -> "The server could not complete this file operation."
            }
            throw LiveFilesFailure(code, message)
        }
    }

    internal suspend fun podmanRequest(sessionId: String, request: io.nexora.mock.apps.live.PodmanRequest): JSONObject =
        protectedRequest(sessionId, request.path, if (request.post) JSONObject() else null)

    suspend fun administrators(sessionId: String): AdministratorDirectory =
        AdministratorDirectory.decode(protectedRequest(sessionId, "admin/accounts"))

    suspend fun manageAdministrator(sessionId: String, change: AdministratorChange, password: String) {
        require(change.accountId != 0L && password.toByteArray().size in 1..512)
        val payload = JSONObject().put("account_id", change.accountId).put("password", password)
        val path = when (change) {
            is AdministratorChange.Remove -> "admin/remove"
            is AdministratorChange.RevokeDevice -> {
                require(change.accountId > 0 && tokenPattern.matches(change.deviceId))
                payload.put("device_id", change.deviceId)
                "admin/revoke-device"
            }
        }
        protectedRequest(sessionId, path, payload)
    }

    suspend fun notificationSync(sessionId: String, after: Long? = null): JSONObject =
        protectedRequest(sessionId, notificationsPath(after))

    suspend fun notificationAction(sessionId: String, action: String, notificationId: Long? = null): JSONObject {
        require(action in setOf("read", "acknowledge", "dismiss", "read_all"))
        require(if (action == "read_all") notificationId == null else notificationId != null && notificationId > 0)
        val payload = JSONObject().put("action", action)
        notificationId?.let { payload.put("id", it.toString()) }
        return protectedRequest(sessionId, "notifications/read", payload)
    }

    /** Reads encrypted remembered credentials without changing visible sign-in state. */
    suspend fun backgroundNotifications(after: Long? = null, cursorFor: ((String) -> Long?)? = null):
        Pair<String, JSONObject>? = withContext(Dispatchers.IO) {
        val record = vault.read() ?: return@withContext null
        val bearer = record.rememberedToken ?: return@withContext null
        if (record.connection.ca == null) return@withContext null
        val account = api.request(record.connection, "auth/me", bearer)
        val scope = notificationScope(record.connection.pairing, account.getString("username"), account.administratorId())
        val page = api.request(record.connection, notificationsPath(cursorFor?.invoke(scope) ?: after), bearer)
        if (unchangedBackgroundRecord(record)) scope to page else null
    }

    private fun unchangedBackgroundRecord(expected: PairedRecord): Boolean {
        val current = vault.read() ?: return false
        return current.rememberedToken == expected.rememberedToken &&
            current.connection.pairing == expected.connection.pairing &&
            current.connection.ca == expected.connection.ca
    }

    private suspend fun protectedRequest(sessionId: String, path: String, payload: JSONObject? = null): JSONObject {
        val (epoch, paired, bearer) = mutex.withLock {
            val epoch = currentGeneration()
            check(hasCurrentAccess() && session?.id == sessionId)
            Triple(epoch, checkNotNull(connection.value), checkNotNull(token))
        }
        val response = try {
            withContext(Dispatchers.IO) { api.request(paired, path, bearer, payload) }
        } catch (failure: ApiFailure) {
            if (failure.status == 401 || failure.status == 0) serialized {
                if (currentGeneration() == epoch && session?.id == sessionId && token == bearer &&
                    connection.value?.pairing == paired.pairing && connection.value?.ca == paired.ca
                ) {
                    if (failure.status == 401) {
                        try {
                            // Keep current identity and observation time when verification raced this request.
                            clearSession(checkNotNull(connection.value))
                            grant(epoch, AuthState.SignedOut(failure.message))
                        } catch (error: Exception) {
                            loseAccess(epoch, message(error))
                            throw error
                        }
                    } else {
                        loseAccess(epoch, message(failure), failure.connectivityFailure)
                    }
                }
            }
            throw failure
        }
        return mutex.withLock {
            requireCurrent(epoch)
            check(hasCurrentAccess() && session?.id == sessionId && token == bearer &&
                connection.value?.pairing == paired.pairing && connection.value?.ca == paired.ca)
            response
        }
    }

    private fun verifyHealth(stored: PairedConnection): PairedConnection {
        val health = api.request(stored, "health")
        if (health.optString("service") != "nexora" || health.optString("status") != "online") {
            throw ApiFailure(0, "The verified endpoint did not report a healthy Nexora server.")
        }
        val ca = stored.ca ?: api.retrieveCa(stored)
        return stored.copy(ca = ca, lastVerifiedAt = now())
    }

    private fun saveVerified(verified: PairedConnection) {
        val before = connection.value
        // Verification time and uptime are refreshed in memory. Pairing, login and logout
        // persist their credentials immediately, and a changed certificate or identity is saved here.
        if (before == null || before.pairing != verified.pairing || before.ca != verified.ca ||
            before.server?.name != verified.server?.name || before.server?.platform != verified.server?.platform
        ) {
            vault.write(PairedRecord(verified, token.takeIf { remembered }))
        }
        mutableConnection.value = verified
    }

    private fun clearSession(stored: PairedConnection) {
        clearCachedSession()
        session = null
        token = null
        remembered = false
        try {
            vault.write(PairedRecord(stored, null))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            vault.clear()
            mutableConnection.value = null
            throw failure
        }
    }

    private fun asSession(account: JSONObject, remember: Boolean): AuthSession {
        val seconds = account.getLong("expires_at")
        val current = now()
        if (seconds <= current / 1000 || seconds > current / 1000 + 86_700) {
            throw ApiFailure(401, "Your session has expired. Check the phone's clock and sign in again.")
        }
        val username = account.getString("username")
        require(username.matches(Regex("[a-z0-9][a-z0-9_.-]{2,31}")))
        return AuthSession(session?.id ?: UUID.randomUUID().toString(), username, seconds * 1000, remember,
            administratorId = account.administratorId())
    }

    private fun enter(epoch: Long, active: AuthSession) = synchronized(accessLock) {
        requireCurrent(epoch)
        val username = active.accountId
        session = active
        cachedSession = active
        cacheDisplayAllowed = true
        grant(epoch, AuthState.SignedIn(AdministratorAccount(username, username, username, true, false), active))
    }

    private fun clearCachedSession() = synchronized(accessLock) {
        cachedSession = null
        cacheDisplayAllowed = false
    }

    private fun identity(connection: PairedConnection, token: String): PairedServer {
        val identity = api.request(connection, "server", token)
        val name = identity.getString("name")
        val platform = identity.getString("platform")
        require(name.length in 1..253 && platform.length in 1..80 && (name + platform).none(Char::isISOControl))
        val hostname = identity.optString("hostname").takeIf {
            !identity.isNull("hostname") && it.isNotBlank() && it.length <= 253 && it.none(Char::isISOControl)
        }
        val uptime = identity.opt("uptime_seconds")
        val seconds = (uptime as? Number)?.takeIf { it is Long || it is Int }?.toLong()?.takeIf { it >= 0 }
        return PairedServer(name, platform, hostname, seconds)
    }

    private fun revoke(connection: PairedConnection, token: String): Boolean = try {
        api.request(connection, "auth/logout", token)
        true
    } catch (failure: ApiFailure) {
        failure.status == 401
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        false
    }

    private fun currentGeneration() = synchronized(accessLock) { generation }

    private fun requireCurrent(epoch: Long) {
        if (currentGeneration() != epoch) throw ApiFailure(0, "The NetBird connection changed. Retry to verify the server.")
    }

    private fun grant(epoch: Long, access: AuthState) = synchronized(accessLock) {
        requireCurrent(epoch)
        verifiedUntil = elapsedMillis() + 20_000L
        mutableState.value = access
    }

    private fun publish(access: AuthState): AuthState = synchronized(accessLock) {
        verifiedUntil = 0
        mutableState.value = access
        access
    }

    private fun loseAccess(epoch: Long, reason: String, connectivityFailure: Boolean = false) = synchronized(accessLock) {
        if (epoch == generation) {
            cacheDisplayAllowed = cacheDisplayAllowed && connectivityFailure
            publish(AuthState.ConnectionLost(reason))
        }
    }

    private suspend fun <T> serialized(block: () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) { block() }
    }

    private fun message(failure: Exception): String = when (failure) {
        is CertificateException -> "The retrieved server CA did not match the pairing."
        is ApiFailure -> failure.message.orEmpty()
        else -> "Nexora could not read the server response or secure local pairing data."
    }

    companion object {
        private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
        private var instance: PairedAuthRepository? = null

        @Synchronized
        fun forContext(context: Context): PairedAuthRepository {
            instance?.let { return it }
            val app = context.applicationContext
            val idStore = DeviceIdStore(app)
            val repository = PairedAuthRepository(PairedApi(app), PairingVault(app), SystemClock::elapsedRealtime,
                deviceId = idStore::readOrCreate)
            val manager = app.getSystemService(ConnectivityManager::class.java)
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (repository.connection.value != null) repository.networkChanged()
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        val access = repository.state.value
                        if (access is AuthState.SignedIn || access is AuthState.SignedOut) repository.networkChanged()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    val paired = repository.connection.value?.pairing ?: return
                    val access = repository.state.value
                    if ((access is AuthState.SignedIn || access is AuthState.SignedOut) &&
                        manager.overlayNetwork(paired) == null
                    ) repository.networkChanged()
                }
            })
            instance = repository
            return repository
        }
    }
}

private class PairingVault(context: Context) : PairingStorage {
    private val file = AtomicFile(File(context.noBackupFilesDir, "nexora.pairing.v1"))
    private val keyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "nexora-pairing-v1"

    override fun read(): PairedRecord? {
        val contents = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        require(contents.size in 29..16_384)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = keyStore.getKey(alias, null) as? SecretKey ?: error("Missing pairing key")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, contents.copyOfRange(0, 12)))
        val bytes = cipher.doFinal(contents, 12, contents.size - 12)
        return try {
            val record = JSONObject(bytes.toString(Charsets.UTF_8))
            val fields = record.getJSONObject("pairing")
            require(fields.getInt("version") == 1)
            val pairing = Pairing.stored(fields)
            val token = record.optString("token").takeIf { it.isNotEmpty() }
            require(token == null || token.matches(Regex("[A-Za-z0-9_-]{43}")))
            val ca = record.optString("ca").takeIf(String::isNotEmpty)
            require(ca == null || ca.length <= 8192)
            val name = record.optString("name")
            val platform = record.optString("platform")
            val server = if (name.isNotEmpty() && platform.isNotEmpty()) PairedServer(name, platform) else null
            PairedRecord(PairedConnection(pairing, ca, server, record.optLong("last_verified")), token)
        } finally {
            bytes.fill(0)
        }
    }

    override fun write(record: PairedRecord) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = keyStore.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        ).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        val bytes = JSONObject().put("pairing", record.connection.pairing.json()).put("token", record.rememberedToken)
            .put("ca", record.connection.ca).put("name", record.connection.server?.name)
            .put("platform", record.connection.server?.platform)
            .put("last_verified", record.connection.lastVerifiedAt)
            .toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            cipher.iv + cipher.doFinal(bytes)
        } finally {
            bytes.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(encrypted)
            output.fd.sync()
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    override fun clear() {
        keyStore.deleteEntry(alias)
        file.delete()
    }
}


private fun JSONObject.administratorId(): Long? = optLong("id").takeIf { it > 0 }

internal fun notificationScope(pairing: Pairing, username: String, administratorId: Long? = null): String {
    require(username.matches(Regex("[a-z0-9][a-z0-9_.-]{2,31}")))
    val account = administratorId?.takeIf { it > 0 }?.let { "account-$it" } ?: "username-$username"
    return "${pairing.address}|${pairing.fingerprint}|$account"
}

private fun notificationsPath(after: Long?): String {
    require(after == null || after >= 0L)
    return if (after == null) "notifications" else "notifications?after=$after"
}

private class DeviceIdStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "nexora.device.v1"))

    @Synchronized
    fun readOrCreate(): String {
        try {
            return file.readFully().toString(Charsets.US_ASCII).also { require(Pairing.isEnrollmentToken(it)) }
        } catch (_: FileNotFoundException) {
            val id = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val output = file.startWrite()
            try {
                output.write(id.toByteArray(Charsets.US_ASCII))
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
            return id
        }
    }
}
