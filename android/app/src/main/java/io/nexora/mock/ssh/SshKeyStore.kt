package io.nexora.mock.ssh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

internal data class SshPublicKey(val text: String, val fingerprint: String)

internal const val SSH_ED25519 = "ssh-ed25519"
private const val NONCE_BYTES = 12
private const val SEED_BYTES = 32
private const val TAG_BYTES = 16
private val keyVersion = byteArrayOf(1)

/** Files are atomic, app-private and excluded from device and cloud backup. */
internal class SshKeyStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "nexora-ssh-key"))
    private val alias = "nexora-ssh-ed25519-v1"

    fun publicKey(): SshPublicKey? = withSeed(::publicFromSeed)

    fun generate(): SshPublicKey = synchronized(lock) {
        publicKey()?.let { return@synchronized it }
        val seed = ByteArray(SEED_BYTES).also(SecureRandom()::nextBytes)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
            check(cipher.iv.size == NONCE_BYTES)
            cipher.updateAAD(keyVersion)
            val result = publicFromSeed(seed)
            val output = file.startWrite()
            try {
                output.write(keyVersion + cipher.iv + cipher.doFinal(seed))
                file.finishWrite(output)
            } catch (failure: Exception) {
                file.failWrite(output)
                throw failure
            }
            result
        } finally {
            seed.fill(0)
        }
    }

    /** The UI must obtain explicit confirmation and end its active SSH session first. */
    fun delete() = synchronized(lock) {
        keyStore().deleteEntry(alias)
        file.delete()
    }

    fun <T> withSeed(block: (ByteArray) -> T): T? {
        val seed = synchronized(lock) { readSeed() } ?: return null
        return try {
            block(seed)
        } finally {
            seed.fill(0)
        }
    }

    private fun readSeed(): ByteArray? {
        val encrypted = try {
            file.openRead().use { input ->
                val bytes = ByteArray(1 + NONCE_BYTES + SEED_BYTES + TAG_BYTES)
                java.io.DataInputStream(input).readFully(bytes)
                require(input.read() == -1 && bytes[0] == keyVersion[0])
                bytes
            }
        } catch (failure: FileNotFoundException) {
            if (file.baseFile.exists()) throw failure
            return null
        }
        val key = keyStore().getKey(alias, null) as? SecretKey ?: error("Missing device key protection")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, encrypted, 1, NONCE_BYTES))
        cipher.updateAAD(keyVersion)
        return cipher.doFinal(encrypted, 1 + NONCE_BYTES, SEED_BYTES + TAG_BYTES)
    }

    private fun encryptionKey(): SecretKey = keyStore().getKey(alias, null) as? SecretKey
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        val lock = Any()
    }
}

private fun publicFromSeed(seed: ByteArray): SshPublicKey {
    val blob = ed25519PublicBlob(seed)
    return SshPublicKey(
        "$SSH_ED25519 ${Base64.getEncoder().encodeToString(blob)} nexora-android",
        sshFingerprint(blob),
    )
}

internal fun ed25519PublicBlob(seed: ByteArray): ByteArray = sshEd25519Blob(
    Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded,
)

internal fun sshEd25519Blob(payload: ByteArray): ByteArray {
    val label = SSH_ED25519.toByteArray(Charsets.US_ASCII)
    return ByteBuffer.allocate(Int.SIZE_BYTES * 2 + label.size + payload.size)
        .putInt(label.size).put(label).putInt(payload.size).put(payload).array()
}

internal fun sshFingerprint(blob: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))
