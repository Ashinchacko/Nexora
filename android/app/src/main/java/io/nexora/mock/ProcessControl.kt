package io.nexora.mock

import io.nexora.mock.extras.LiveProcess
import io.nexora.mock.extras.ProcessesUi
import io.nexora.mock.ssh.SshFailure
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/** No queue or retry. A lost SSH reply does not establish whether a signal was delivered. */
internal class ProcessControl(
    private val administrator: String,
    private val inventory: () -> ProcessesUi,
    private val access: () -> Boolean,
    private val refresh: () -> Unit,
    private val invoke: suspend (ByteArray) -> String,
) {
    private val pending = Mutex()

    suspend fun check(row: LiveProcess): String? = request(row, "check")

    suspend fun perform(row: LiveProcess, action: String): String {
        if (!row.canPerform(action)) return "Action unavailable."
        return request(row, action) ?: "Signal sent. Refreshing process state."
    }

    private suspend fun request(row: LiveProcess, action: String): String? {
        if (!pending.tryLock()) return "A process request is already pending."
        try {
            val snapshot = inventory()
            if (!access() || snapshot.error != null) return "Disconnected. Check your server connection."
            val current = snapshot.rows.singleOrNull { it.key == row.key }
            if (current == null || current.ownerUid != row.ownerUid || current.name != row.name ||
                !current.candidate || (action != "check" && !current.canPerform(action))
            ) return "Process has exited or changed."
            val payload = JSONObject().put("pid", row.pid).put("start_ticks", row.start.toLong())
                .put("boot_id", row.bootId).put("action", action).put("administrator", administrator)
                .put("request_id", UUID.randomUUID().toString()).toString().toByteArray()
            val result = invoke(payload)
            if (!access()) return "Connection lost. Check the process state."
            return when {
                result == (if (action == "check") "allowed" else "sent") -> null
                result == "permission_denied" -> "Permission denied. Use Terminal for privileged management."
                result == "protected_process" -> "Protected system process"
                result == "process_changed" -> "Process has exited or changed."
                result == "invalid_state" -> "Process state changed. Check the available actions."
                else -> "Process helper unavailable. Check the process state in Terminal."
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SshFailure) {
            return when (failure.kind) {
                SshFailure.Kind.AUTHENTICATION, SshFailure.Kind.KEY_MISSING -> "Permission denied. Check SSH access in Terminal."
                SshFailure.Kind.HOST_KEY -> "SSH host key mismatch. Verify the server in Terminal."
                else -> "SSH disconnected. Check the process state."
            }
        } catch (_: Exception) {
            return "SSH response unavailable. Check the process state."
        } finally {
            pending.unlock()
            if (action != "check") refresh()
        }
    }
}
