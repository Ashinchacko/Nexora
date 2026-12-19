package io.nexora.mock.auth

import android.content.Context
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
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class PairedServer(val name: String, val platform: String)
private data class PairedRecord(val pairing: Pairing, val rememberedToken: String?)

internal class PairedAuthRepository(context: Context) : AuthRepository {
    private val vault = PairingVault(context)
    private val api = PairedApi(context)
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<AuthState>(AuthState.Restoring)
    override val state = mutableState.asStateFlow()
    private val mutablePairing = MutableStateFlow<Pairing?>(null)
    val pairing = mutablePairing.asStateFlow()
    private val mutableServer = MutableStateFlow<PairedServer?>(null)
    val server = mutableServer.asStateFlow()
    private var loaded = false
    private var token: String? = null
    private var session: AuthSession? = null
    private var remembered = false
    private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")

    suspend fun pair(candidate: Pairing): AuthResult = serialized {
        if (token != null) return@serialized AuthResult(false, "End the current session before re-pairing.")
        attempt {
            val health = api.request(candidate, "health")
            if (health.optString("service") != "nexora" || health.optString("status") != "online") {
                throw ApiFailure(0, "The verified endpoint did not report a healthy Nexora server.")
            }
            vault.write(PairedRecord(candidate, null))
            mutablePairing.value = candidate
            mutableState.value = AuthState.SignedOut()
            AuthResult(true, "")
        }
    }

    suspend fun forget(): AuthResult = serialized {
        attempt {
            val current = token
            val pairing = mutablePairing.value
            if (pairing != null && current != null) {
                runCatching { api.request(pairing, "auth/logout", current) }
            }
            vault.clear()
            token = null
            session = null
            remembered = false
            mutablePairing.value = null
            mutableServer.value = null
            mutableState.value = AuthState.SignedOut()
            AuthResult(true, "")
        }
    }

    override suspend fun refresh(): AuthState = serialized {
        try {
            if (!loaded) {
                loaded = true
                vault.read()?.let {
                    mutablePairing.value = it.pairing
                    token = it.rememberedToken
                    remembered = token != null
                }
            }
            val pairing = mutablePairing.value
            val current = token
            if (pairing != null && current != null) {
                if (session?.expiresAt?.let { it <= System.currentTimeMillis() } == true) {
                    clearSession(pairing)
                    mutableState.value = AuthState.SignedOut("Your session has expired. Sign in again.")
                } else {
                    val account = api.request(pairing, "auth/me", current)
                    val identity = mutableServer.value ?: serverIdentity(pairing, current)
                    enter(account, identity)
                }
            } else if (mutableState.value is AuthState.Restoring) {
                mutableState.value = AuthState.SignedOut()
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (failure is ApiFailure && failure.status == 401) {
                mutablePairing.value?.let { runCatching { clearSession(it) } }
            }
            mutableState.value = AuthState.SignedOut(message(failure))
        }
        mutableState.value
    }

    override suspend fun signIn(
        username: String, password: String, remember: Boolean, serverAvailable: Boolean,
    ): AuthResult = serialized {
        val pairing = mutablePairing.value ?: return@serialized AuthResult(false, "Pair the server first.")
        if (token != null) return@serialized AuthResult(false, "Reconnect to NetBird to resume or end your session.")
        if (username.trim().length !in 3..32 || password.toByteArray().size !in 1..512) {
            return@serialized AuthResult(false, "Check the administrator username and password.")
        }
        attempt {
            val account = api.request(pairing, "auth/login", payload = JSONObject()
                .put("username", username.trim()).put("password", password))
            val issuedToken = account.getString("token").also { require(tokenPattern.matches(it)) }
            try {
                val identity = serverIdentity(pairing, issuedToken)
                val verified = asSession(account, remember)
                if (remember) vault.write(PairedRecord(pairing, issuedToken))
                token = issuedToken
                remembered = remember
                enter(account, identity, verified)
            } catch (failure: Exception) {
                runCatching { api.request(pairing, "auth/logout", issuedToken) }
                throw failure
            }
            AuthResult(true, "")
        }
    }

    override suspend fun signOut(sessionId: String): AuthResult = serialized {
        val pairing = mutablePairing.value ?: return@serialized AuthResult(false, "No paired server.")
        val current = token ?: return@serialized AuthResult(true, "")
        if (sessionId.isNotEmpty() && session?.id != sessionId) {
            return@serialized AuthResult(false, "The session has already changed.")
        }
        attempt {
            try {
                api.request(pairing, "auth/logout", current)
            } catch (failure: ApiFailure) {
                if (failure.status != 401) throw failure
            }
            clearSession(pairing)
            mutableState.value = AuthState.SignedOut()
            AuthResult(true, "")
        }
    }

    override suspend fun switchAccount(sessionId: String): AuthResult = signOut(sessionId)

    override suspend fun changePassword(actorSessionId: String, currentPassword: String, newPassword: String) =
        AuthResult(false, "Manage the administrator on the Arch server.")

    private fun clearSession(pairing: Pairing) {
        session = null
        token = null
        remembered = false
        mutableServer.value = null
        mutableState.value = AuthState.SignedOut()
        vault.write(PairedRecord(pairing, null))
    }

    private fun asSession(account: JSONObject, remember: Boolean): AuthSession {
        val expiresSeconds = account.getLong("expires_at")
        val now = System.currentTimeMillis()
        if (expiresSeconds <= now / 1000 || expiresSeconds > now / 1000 + 86_700) {
            throw ApiFailure(401, "Your session has expired. Check the phone's clock and sign in again.")
        }
        return AuthSession(session?.id ?: UUID.randomUUID().toString(), account.getString("username"),
            expiresSeconds * 1000, remember)
    }

    private fun enter(account: JSONObject, identity: PairedServer, verified: AuthSession = asSession(account, remembered)) {
        session = verified
        mutableServer.value = identity
        val username = verified.accountId
        mutableState.value = AuthState.SignedIn(AdministratorAccount(username, username, username, true, false), verified)
    }

    private fun serverIdentity(pairing: Pairing, token: String): PairedServer {
        val identity = api.request(pairing, "server", token)
        val name = identity.getString("name")
        val platform = identity.getString("platform")
        require(name.length in 1..253 && platform.length in 1..80 &&
            (name + platform).none(Char::isISOControl))
        return PairedServer(name, platform)
    }

    private suspend fun <T> serialized(block: () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) { block() }
    }

    private fun attempt(block: () -> AuthResult): AuthResult = try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        AuthResult(false, message(failure))
    }

    private fun message(failure: Exception): String = (failure as? ApiFailure)?.message
        ?: "Nexora could not read the server response or secure local pairing data."
}

private class PairingVault(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "nexora.pairing.v1"))
    private val keyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "nexora-pairing-v1"

    fun read(): PairedRecord? {
        val contents = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        require(contents.size in 29..4096)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = keyStore.getKey(alias, null) as? SecretKey ?: error("Missing pairing key")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, contents.copyOfRange(0, 12)))
        val bytes = cipher.doFinal(contents, 12, contents.size - 12)
        return try {
            val record = JSONObject(bytes.toString(Charsets.UTF_8))
            val pairing = Pairing.qr(record.getJSONObject("pairing").toString())
            val token = record.optString("token").takeIf { it.isNotEmpty() }
            require(token == null || token.matches(Regex("[A-Za-z0-9_-]{43}")))
            PairedRecord(pairing, token)
        } finally {
            bytes.fill(0)
        }
    }

    fun write(record: PairedRecord) {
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
        val bytes = JSONObject().put("pairing", record.pairing.json()).put("token", record.rememberedToken)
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

    fun clear() {
        keyStore.deleteEntry(alias)
        file.delete()
    }
}
