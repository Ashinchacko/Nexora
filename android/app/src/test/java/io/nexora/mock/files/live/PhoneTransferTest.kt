package io.nexora.mock.files.live

import io.nexora.mock.auth.Pairing
import io.nexora.mock.auth.SshTarget
import io.nexora.mock.ssh.SftpFailure
import io.nexora.mock.ssh.SshFailure
import java.io.IOException
import java.io.RandomAccessFile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = Pairing.manual("https://100.66.77.88:8443", "AB".repeat(32))
        .withSsh(SshTarget(22, "owner", "ssh-ed25519", "SHA256:" + "A".repeat(43)))
    private val task = PhoneTransfer(upload = false, name = "a.txt", uri = "content://docs/file",
        remote = TransferEndpoint("/home/owner/a.txt", 137, "f:1:2:3:4"), size = 4,
        state = "running", sha256 = digest("text".toByteArray()))

    @Test fun ledgerScopeIncludesAccountHostPinAndServerIdentity() {
        val store = TransferLedger(temp.root, server)
        store.save(listOf(task))
        assertEquals(listOf(task), TransferLedger(temp.root, server).load())
        val ssh = requireNotNull(server.ssh)
        listOf(server.withSsh(ssh.copy(username = "someone")),
            server.withSsh(ssh.copy(hostKeyFingerprint = "SHA256:B" + "A".repeat(42))),
            Pairing.manual(server.address, "CC".repeat(32)).withSsh(ssh)).forEach { different ->
            val other = TransferLedger(temp.root, different)
            assertTrue(other.load().isEmpty())
            assertTrue(other.usedElsewhere(task.uri))
        }
        store.save(listOf(task.copy(state = "succeeded")))
        assertFalse(TransferLedger(temp.root, server.withSsh(ssh.copy(port = 2222))).usedElsewhere(task.uri))
    }

    @Test fun stagedFolderFilesKeepTheirOriginalTreeGrantAndParentIdentity() {
        val upload = task.copy(upload = true, sourceTree = "content://docs/tree/parent",
            parentKey = folderInodeKey("310:27:123:234:5"))
        val store = TransferLedger(temp.root, server)
        store.save(listOf(upload))
        val restored = store.load().single()
        assertEquals(upload, restored)
        assertEquals("content://docs/tree/parent", restored.grantUri)
        assertEquals("310:27", restored.parentKey)
        assertThrows(IllegalArgumentException::class.java) {
            PhoneTransfer.decode(restored.encode().put("parentKey", "/different"))
        }
    }

    @Test fun restoreValidatesIdentifiersPathsSchemesAndCheckpoints() {
        listOf("id" to "../../another", "path" to "/home/owner/.ssh/key", "offset" to 5L,
            "uri" to "file:///private", "sha256" to "invalid", "state" to "unknown", "offset" to 1L).forEach { (k, v) ->
            assertThrows(IllegalArgumentException::class.java) { PhoneTransfer.decode(task.encode().put(k, v)) }
        }
        assertEquals("queued", task.recovered(500).state)
        assertEquals("paused", task.change(TransferAction.Pause).recovered(500).state)
        assertEquals("succeeded", task.copy(state = "succeeded").recovered(500).state)
    }

    @Test fun resumesAtDurableBoundaryAndDiscardsUnacknowledgedTail() {
        val data = ByteArray(BLOCK_BYTES + 73) { (it % 113).toByte() }
        val part = temp.newFile()
        val original = task.copy(size = data.size.toLong(), sha256 = digest(data))
        var checkpoint = original
        assertThrows(IOException::class.java) {
            stageDownload(part, original, {}, { _, receive -> receive(data.inputStream()) }) {
                checkpoint = it
                throw IOException("Simulated disconnect")
            }
        }
        assertEquals(BLOCK_BYTES.toLong(), checkpoint.offset)
        part.appendBytes("extra".toByteArray())
        val saved = PhoneTransfer.decode(checkpoint.encode())
        stageDownload(part, saved, {}, { offset, receive ->
            assertEquals(saved.offset, offset)
            receive(data.inputStream(offset.toInt(), data.size - offset.toInt()))
        }) { checkpoint = it }
        assertEquals(data.size.toLong(), checkpoint.offset)
        assertArrayEquals(data, part.readBytes())
    }

    @Test fun rejectsChangedRemoteContentOrCorruptedPrivatePartialBeforeAppending() {
        val part = temp.newFile()
        val data = "text".toByteArray()
        part.writeBytes(data)
        val done = task.copy(offset = task.size, prefix = nextPrefix(null, data, data.size))
        assertThrows(LiveFilesFailure::class.java) { done.verifyDownload(4, digest("test".toByteArray())) }
        RandomAccessFile(part, "rw").use { it.write(0) }
        assertThrows(LiveFilesFailure::class.java) {
            stageDownload(part, done, {}, { _, _ -> fail("No append permitted") }, { fail("No checkpoint allowed") })
        }
        assertThrows(LiveFilesFailure::class.java) {
            stageDownload(part, task, {}, { _, receive -> receive("test".byteInputStream()) }, {})
        }
    }

    @Test fun uploadResponsesMustMatchOriginalRequestAndAcknowledgedLength() {
        val upload = task.copy(upload = true)
        val reply = JSONObject().put("transferId", upload.id).put("offset", 4).put("size", 4)
            .put("path", upload.remote.path).put("mountId", upload.remote.mountId)
            .put("sha256", upload.sha256).put("status", "succeeded")
        assertEquals("succeeded", upload.verifyUpload(reply))
        listOf("transferId" to "different", "offset" to 3, "size" to 5, "path" to "/other",
            "mountId" to 21, "sha256" to digest(ByteArray(4)), "status" to "unexpected").forEach { (k, v) ->
            assertThrows(LiveFilesFailure::class.java) { upload.verifyUpload(JSONObject(reply.toString()).put(k, v)) }
        }
    }

    @Test fun retriesOnlyTransientFailuresAndCapsDelay() {
        val first = task.afterFailure(SftpFailure(SftpFailure.Kind.CONNECTION), 500)
        assertEquals("waiting", first.state)
        assertEquals(2_500L, first.nextTry)
        val later = first.copy(failures = 5).afterFailure(SshFailure(SshFailure.Kind.NO_VPN), 500)
        assertEquals(30_500L, later.nextTry)
        listOf(SshFailure.Kind.AUTHENTICATION, SshFailure.Kind.HOST_KEY, SshFailure.Kind.KEY_MISSING).forEach {
            val blocked = task.afterFailure(SshFailure(it), 500)
            assertEquals("blocked", blocked.state)
            assertFalse(blocked.pending)
            assertEquals("queued", blocked.change(TransferAction.Retry).state)
        }
        assertEquals("failed", task.afterFailure(LiveFilesFailure("file_changed", "Changed"), 500).state)
        assertFalse(task.afterFailure(SecurityException(), 500).pending)
    }

    @Test fun restartAndCancelArePersistedCommandsAndCannotReplayCompletedWork() {
        val paused = task.change(TransferAction.Pause)
        assertEquals("queued", paused.change(TransferAction.Resume).state)
        val restart = PhoneTransfer.decode(paused.change(TransferAction.Restart).encode())
        assertTrue(restart.cleanup && restart.restart)
        assertTrue(restart.recovered(0).pending)
        val cancelled = PhoneTransfer.decode(task.change(TransferAction.Cancel).encode())
        assertTrue(cancelled.cleanup && !cancelled.restart)
        assertTrue(task.copy(state = "succeeded").actions.isEmpty())
        assertTrue(task.copy(publishing = true).actions.isEmpty())
    }

    @Test fun prefixVerificationConsumesExactlyTheAcknowledgedBytes() {
        val source = "text".byteInputStream()
        assertEquals(digest("te".toByteArray()), source.hashBytes(2, {}, exact = false))
        assertEquals('x'.code, source.read())
        assertThrows(LiveFilesFailure::class.java) { "short".byteInputStream().hashBytes(6, {}) }
        assertThrows(LiveFilesFailure::class.java) { "long".byteInputStream().hashBytes(3, {}) }
        assertEquals(digest(ByteArray(0)), ByteArray(0).inputStream().hashBytes(0, {}))
    }
}
