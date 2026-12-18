package io.nexora.mock.transport

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One live session per pairing. Call on an IO dispatcher. Never used by demo auth. */
internal class AndroidVault(
    context: Context,
    profile: String,
    origin: String,
    serverId: String,
) : Vault {
    private val binding = sessionBinding(profile, origin, serverId)
    private val alias = "nexora.session.v1." + Base64.getUrlEncoder().withoutPadding().encodeToString(binding)
    private val file = File(context.noBackupFilesDir, alias)

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun read(): String? = synchronized(lock) {
        if (!file.exists()) return@synchronized null
        try {
            val key = checkNotNull(store().getKey(alias, null) as? SecretKey)
            require(file.length() in 29L..MAX_BYTES)
            SessionCipher.open(key, binding, file.readBytes())
        } catch (_: Exception) {
            // Invalidated keys, truncated writes and failed authentication all require sign-in.
            clear()
            null
        }
    }

    override fun write(value: String) = synchronized(lock) {
        clear()
        try {
            val spec = KeyGenParameterSpec.Builder(
                alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            val key = KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
                init(spec)
            }.generateKey()
            val sealed = SessionCipher.seal(key, binding, value)
            require(sealed.size <= MAX_BYTES)
            file.outputStream().use {
                it.write(sealed)
                it.fd.sync()
            }
        } catch (failure: Exception) {
            clear()
            throw failure
        }
    }

    override fun clear() {
        synchronized(lock) {
            // Invalidate even a copied ciphertext and attempt both operations on failure.
            try {
                val keys = store()
                if (keys.containsAlias(alias)) keys.deleteEntry(alias)
            } finally {
                check(file.delete() || !file.exists()) { "Cannot remove protected session" }
            }
        }
    }

    private companion object {
        val lock = Any()
        const val MAX_BYTES = 128L * 1024
    }
}

internal fun sessionBinding(profile: String, origin: String, serverId: String): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    for (part in listOf(profile, origin, serverId)) {
        require(part.isNotBlank())
        hash.update(MessageDigest.getInstance("SHA-256").digest(part.toByteArray()))
    }
    return hash.digest()
}

internal object SessionCipher {
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    fun seal(key: SecretKey, binding: ByteArray, value: String): ByteArray {
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(binding)
        return cipher.iv + cipher.doFinal(value.toByteArray())
    }

    fun open(key: SecretKey, binding: ByteArray, sealed: ByteArray): String {
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV_BYTES))
        cipher.updateAAD(binding)
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES).decodeToString()
    }
}
