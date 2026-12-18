package io.nexora.mock.auth

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.json.JSONArray
import org.json.JSONObject

/** Stores only local mock verifiers and the remembered mock session. */
internal interface MockAuthStore {
    fun read(): String?
    fun write(value: String): Boolean
}

internal class PreferencesMockAuthStore(context: Context) : MockAuthStore {
    private val prefs = context.getSharedPreferences("nexora_mock_admin_auth", Context.MODE_PRIVATE)
    override fun read(): String? = prefs.getString("ledger", null)
    override fun write(value: String): Boolean = prefs.edit().putString("ledger", value).commit()
}

internal data class MockPasswordVerifier(val salt: String, val digest: String)
internal data class MockAdministrator(val account: AdministratorAccount, val password: MockPasswordVerifier?, val removed: Boolean = false)

internal data class MockAuthLedger(
    val accounts: List<MockAdministrator>,
    val sessions: List<AuthSession> = emptyList(),
    val rememberedSessionId: String? = null,
) {
    fun encode(): String = JSONObject().put("version", 1)
        .put("remembered", rememberedSessionId ?: JSONObject.NULL)
        .put("admins", JSONArray().apply {
            accounts.forEach { row ->
                put(JSONObject().put("id", row.account.id).put("name", row.account.displayName)
                    .put("username", row.account.username).put("enabled", row.account.enabled)
                    .put("change", row.account.requirePasswordChange).put("removed", row.removed)
                    .put("salt", row.password?.salt ?: JSONObject.NULL)
                    .put("verifier", row.password?.digest ?: JSONObject.NULL))
            }
        })
        .put("sessions", JSONArray().apply {
            sessions.filter { it.remembered }.forEach { session ->
                put(JSONObject().put("id", session.id).put("account", session.accountId)
                    .put("issued", session.issuedAt).put("expires", session.expiresAt))
            }
        }).toString()

    companion object {
        fun decode(encoded: String): MockAuthLedger {
            val json = JSONObject(encoded)
            require(json.getInt("version") == 1)
            val accounts = json.getJSONArray("admins").objects().map { row ->
                val removed = row.getBoolean("removed")
                val password = if (removed) null else MockPasswordVerifier(row.getString("salt"), row.getString("verifier"))
                require(password == null || (password.salt.matches(hexSalt) && password.digest.matches(hexDigest)))
                MockAdministrator(
                    AdministratorAccount(
                        row.getString("id"), row.getString("name"), row.getString("username"),
                        row.getBoolean("enabled"), row.getBoolean("change"),
                    ), password, removed,
                )
            }
            require(accounts.any { !it.removed && it.account.enabled })
            require(accounts.map { it.account.id }.distinct().size == accounts.size)
            require(accounts.filterNot { it.removed }.map { it.account.username }.distinct().size == accounts.count { !it.removed })
            val sessions = json.getJSONArray("sessions").objects().map {
                AuthSession(it.getString("id"), it.getString("account"), it.getLong("expires"), true, it.getLong("issued"))
            }
            return MockAuthLedger(accounts, sessions, json.takeUnless { it.isNull("remembered") }?.getString("remembered"))
        }

        private fun JSONArray.objects() = List(length(), ::getJSONObject)
        private val hexSalt = Regex("[0-9a-f]{32}")
        private val hexDigest = Regex("[0-9a-f]{64}")
    }
}

internal object MockPasswords {
    private val random = SecureRandom()
    private const val iterations = 210_000

    fun create(password: String): MockPasswordVerifier {
        val salt = ByteArray(16).also(random::nextBytes)
        val digest = derive(password, salt)
        return try {
            MockPasswordVerifier(salt.hex(), digest.hex())
        } finally {
            digest.fill(0)
        }
    }

    fun verifies(password: String, verifier: MockPasswordVerifier): Boolean {
        val expected = verifier.digest.bytes()
        val actual = derive(password, verifier.salt.bytes())
        return try {
            MessageDigest.isEqual(expected, actual)
        } finally {
            actual.fill(0)
            expected.fill(0)
        }
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val chars = password.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    private fun String.bytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
