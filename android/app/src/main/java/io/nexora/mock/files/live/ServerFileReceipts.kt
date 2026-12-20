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
internal class ServerFileReceipts(context: Context, pairing: Pairing) {
    private val scope = listOf(pairing.address, pairing.fingerprint, pairing.ssh?.username,
        pairing.ssh?.port, pairing.ssh?.hostKeyFingerprint).joinToString("|")
    private val key = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }
    private val file = AtomicFile(File(context.noBackupFilesDir, "files-requests/$key.json"))

    @Synchronized
    fun create(operation: String, path: String, destination: String?, conflict: String?): String {
        val entries = load()
        if (entries.count { it.optString("status") == "unconfirmed" } >= 48) {
            throw LiveFilesFailure("busy", "Resolve outstanding Files requests before submitting more.")
        }
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val task = JSONObject().put("jobId", id).put("op", operation).put("path", path)
            .put("destination", destination ?: JSONObject.NULL).put("conflict", conflict ?: JSONObject.NULL)
            .put("status", "unconfirmed").put("bytes", 0).put("created", now).put("updatedAt", now)
            .put("message", "Waiting to confirm whether the server accepted this operation.")
        store((listOf(task) + entries).take(96))
        return id
    }

    @Synchronized
    fun pending(): List<LiveFileJob> = load().mapNotNull(JSONObject::sshJob)

    @Synchronized
    fun interrupted(id: String) {
        val entries = load()
        val item = entries.firstOrNull { it.optString("jobId") == id } ?: return
        item.put("status", "interrupted").put("updatedAt", System.currentTimeMillis())
            .put("message", "No receipt was found. Check both folders before creating a new request.")
        store(entries)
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
