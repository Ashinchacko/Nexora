package io.nexora.mock.ssh

import com.jcraft.jsch.HostKeyRepository
import java.io.IOException
import java.net.Socket
import java.security.SecureRandom
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SshTransportTest {
    @Test fun pinRejectsAnotherKeyAndUsesOnlyTheDefaultEd25519Format() {
        val trusted = ed25519PublicBlob(ByteArray(32) { 42 })
        val replacement = ed25519PublicBlob(ByteArray(32) { 43 })
        val stages = mutableListOf<SshStage>()
        val pin = HostPin(sshFingerprint(trusted), stages::add)

        assertEquals(HostKeyRepository.OK, pin.check("fixture", trusted))
        assertEquals(HostKeyRepository.OK, pin.check("fixture", trusted))
        assertEquals(listOf(SshStage.AUTHENTICATING), stages)
        assertEquals(HostKeyRepository.CHANGED, pin.check("fixture", replacement))
        assertTrue(pin.rejected)
        val malformed = trusted.copyOfRange(0, 50)
        assertEquals(HostKeyRepository.CHANGED, HostPin(sshFingerprint(malformed)) {}.check("fixture", malformed))
    }

    @Test fun identityProducesAValidEd25519SignatureAndDestroysTheDecryptedSeed() {
        val seed = ByteArray(32).also(SecureRandom()::nextBytes)
        val public = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey()
        val identity = DeviceIdentity(seed)
        val message = "owned SSH server fixture".toByteArray()
        assertFalse(identity.signed)
        assertThrows(IllegalArgumentException::class.java) { identity.getSignature(message, "ssh-rsa") }
        assertArrayEquals(sshEd25519Blob(public.encoded), identity.publicKeyBlob)
        val signature = identity.getSignature(message, SSH_ED25519)
        val raw = signature.takeLast(64).toByteArray()
        assertArrayEquals(sshEd25519Blob(raw), signature)
        assertTrue(Ed25519Signer().run {
            init(false, public)
            update(message, 0, message.size)
            verifySignature(raw)
        })
        assertTrue(identity.signed)
        identity.clear()
        assertArrayEquals(ByteArray(32), seed)
    }

    @Test fun canceledAttemptClosesExistingAndLateSockets() {
        val opened = Socket()
        val delayed = Socket()
        val attempt = SshConnectAttempt()
        attempt.attach(opened)
        attempt.close()
        assertTrue(opened.isClosed)
        assertThrows(IOException::class.java) { attempt.attach(delayed) }
        assertTrue(delayed.isClosed)
    }
}
