package io.nexora.mock.files.live

import android.content.Context
import android.util.AtomicFile
import io.nexora.mock.auth.Pairing
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Records requests before dispatch. Reconnection only queries this receipt, never issues the operation again. */
internal class ServerFileReceipts(private val context: Context, pairing: Pairing) {
    private val scope = listOf(pairing.address, pairing.fingerprint, pairing.ssh?.username,
        pairing.ssh?.port, pairing.ssh?.hostKeyFingerprint).joinToString("|")
    private val key = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }
    private val file = AtomicFile(File(context.noBackupFilesDir, "files-requests/$key.json"))

    @Synchronized
    fun create(operation: String, path: String, destination: String?, conflict: String?, administrator: Boolean = false): LiveFileJob {
        val entries = load()
        if (entries.count { it.optString("status") in setOf("unconfirmed", "queued", "running") } >= 48) {
            throw LiveFilesFailure("busy", "Resolve outstanding Files requests before submitting more.")
        }
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val task = JSONObject().put("jobId", id).put("op", operation).put("path", path)
            .put("destination", destination ?: JSONObject.NULL).put("conflict", conflict ?: JSONObject.NULL)
            .put("administrator", administrator)
            .put("status", "unconfirmed").put("bytes", 0).put("created", now).put("updatedAt", now)
            .put("message", "Waiting to confirm whether the server accepted this operation.")
        val ongoing = entries.filter { it.optString("status") in setOf("unconfirmed", "queued", "running") }
        store((listOf(task) + ongoing + entries.filterNot { it in ongoing }).take(96))
        return checkNotNull(task.sshJob())
    }

    @Synchronized
    fun pending(): List<LiveFileJob> = load().mapNotNull(JSONObject::sshJob)

    @Synchronized
    fun interrupted(id: String) {
        val entries = load()
        val item = entries.firstOrNull { it.optString("jobId") == id } ?: return
        val now = System.currentTimeMillis()
        if (now - item.optLong("created", now) < 120_000) return
        item.put("status", "interrupted").put("updatedAt", now)
            .put("message", if (item.optBoolean("administrator")) {
                "No server receipt was found. Inspect the target before creating a new request."
            } else "No receipt was found. Check both folders before creating a new request.")
        store(entries)
    }

    @Synchronized
    fun observe(job: LiveFileJob) {
        val entries = load()
        val item = entries.firstOrNull { it.optString("jobId") == job.id } ?: return
        if (item.optString("op") != job.operation || item.optString("path") != job.source) return
        when (job.state) {
            "queued", "running" -> {
                val lastUpdate = job.updatedAt ?: System.currentTimeMillis()
                if (item.optString("status") == job.state && item.optLong("bytes") == job.bytes &&
                    item.optLong("updatedAt") == lastUpdate) return
                item.put("status", job.state).put("bytes", job.bytes).put("total", job.total ?: JSONObject.NULL)
                    .put("updatedAt", lastUpdate).put("message", JSONObject.NULL)
                store(entries)
            }
            "succeeded", "skipped", "failed", "cancelled", "interrupted" -> {
                if (item.optBoolean("administrator")) {
                    item.put("status", job.state).put("bytes", job.bytes).put("message", job.message ?: JSONObject.NULL)
                        .put("updatedAt", job.updatedAt ?: System.currentTimeMillis())
                    store(entries)
                } else store(entries.filterNot { it === item })
                val title = when (job.state) {
                    "succeeded" -> "Server file operation completed"
                    "failed", "interrupted" -> "Server file operation needs attention"
                    else -> null
                }
                if (job.operation != "size" && title != null) {
                    PhoneTransferService.report(context, job.id, title, "Open Files → Transfers for details.", "result")
                }
            }
        }
    }

    @Synchronized
    fun forget(id: String) {
        val entries = load()
        val updated = entries.filterNot { it.optString("jobId") == id }
        if (entries.size != updated.size) store(updated)
    }

    private fun load(): List<JSONObject> {
        val data = try {
            file.openRead().use { stream ->
                val size = stream.channel.size()
                if (size > 512 * 1024) throw LiveFilesFailure("invalid_response", "The Files operation ledger is too large.")
                stream.bufferedReader(Charsets.UTF_8).readText()
            }
        } catch (_: java.io.FileNotFoundException) {
            return emptyList()
        }
        val payload = try {
            JSONArray(data)
        } catch (_: org.json.JSONException) {
            throw LiveFilesFailure("invalid_response", "The Files operation ledger cannot be read safely.")
        }
        return (0 until minOf(payload.length(), 96)).map { payload.getJSONObject(it) }
    }

    private fun store(items: List<JSONObject>) {
        val temp = file.startWrite()
        try {
            val data = JSONArray().apply { items.forEach { put(it) } }.toString()
            temp.write(data.toByteArray(Charsets.UTF_8))
            file.finishWrite(temp)
        } catch (failure: Exception) {
            file.failWrite(temp)
            throw failure
        }
    }
}
