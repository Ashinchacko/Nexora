package io.nexora.mock.raid.provision

import android.content.Context
import android.os.SystemClock
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.Base64

internal data class ProvisionDrive(
    val id: String, val device: String, val model: String, val serial: String, val bytes: Long,
    val signatures: List<String>, val mounts: List<String>, val reasons: List<String>, val revision: String,
) {
    val eligible get() = mounts.isEmpty() && reasons.isEmpty()
}

internal data class ProvisionJob(
    val id: String, val name: String, val target: String, val stage: String, val status: String,
    val error: String?, val finished: Long?, val fsid: String?, val total: Long?, val available: Long?,
    val dataPath: String? = null, val completed: List<String> = emptyList(), val formatStarted: Boolean = false,
    val operation: String? = null, val released: List<String> = emptyList(),
) {
    val isDeletion get() = operation == "delete"
}

internal data class RaidDeletionMember(val path: String, val model: String, val serial: String, val sizeBytes: Long? = null)

internal data class RaidDeletionReview(
    val uuid: String, val name: String, val profile: String, val mount: String, val mounts: List<String>,
    val members: List<RaidDeletionMember>, val totalBytes: Long?, val usedBytes: Long?, val snapshotCount: Long?,
    val dependencies: List<String>, val blockers: List<String>, val reviewId: String,
    val subvolumeCount: Long? = null,
) {
    val ready get() = revisionPattern.matches(reviewId) && blockers.isEmpty() && mount in mounts && members.size >= 2 &&
        members.all { it.serial.isNotBlank() } && totalBytes != null && totalBytes > 0 &&
        usedBytes != null && usedBytes <= totalBytes && snapshotCount != null

    fun confirmed(nameEntry: String, acknowledged: Boolean): Boolean =
        ready && acknowledged && nameEntry == name

    fun encode(id: String, serverAt: Long): String {
        require(ready) { "A verified, unblocked deletion review is required." }
        val body = JSONObject().put("id", id).put("delete", uuid).put("review", reviewId)
            .put("reviewed_at", serverAt).toString()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray(Charsets.UTF_8))
    }
}

internal data class ProvisionArrayHealth(
    val uuid: String, val target: String, val status: String?, val started: String?,
    val progress: Long?, val errorSummary: String?, val deviceErrors: Map<String, Long>,
)

internal data class ProvisionPlan(
    val profile: String, val name: String, val label: String, val target: String, val subvolume: String,
    val purpose: String, val snapshot: String, val drives: List<ProvisionDrive>, val erase: Boolean,
    val confirmation: String, val calendar: String? = null, val daily: Int? = null,
    val weekly: Int? = null, val monthly: Int? = null,
) {
    fun encode(id: String, serverAt: Long): String {
        val devices = drives.map {
            JSONObject().put("id", it.id).put("revision", it.revision)
        }
        val body = JSONObject().put("id", id).put("name", name).put("label", label).put("target", target)
            .put("profile", profile).put("subvolume", subvolume).put("purpose", purpose).put("snapshot", snapshot)
            .put("devices", JSONArray(devices)).put("erase", erase).put("confirmation", confirmation)
            .put("calendar", calendar ?: JSONObject.NULL).put("daily", daily ?: JSONObject.NULL)
            .put("weekly", weekly ?: JSONObject.NULL).put("monthly", monthly ?: JSONObject.NULL)
            .put("reviewed_at", serverAt).toString()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray(Charsets.UTF_8))
    }
}

internal data class ProvisionState(
    val drives: List<ProvisionDrive> = emptyList(), val jobs: List<ProvisionJob> = emptyList(),
    val fresh: Boolean = false, val loading: Boolean = false, val error: String? = null,
    val loaded: Boolean = false, val pendingAuthorization: Boolean = false,
    val account: String? = null, val serverAt: Long = 0L,
    val arrays: List<ProvisionArrayHealth> = emptyList(),
    val deletionReviews: List<RaidDeletionReview> = emptyList(),
)

private val idPattern = Regex("[0-9a-f]{32}")
private val revisionPattern = Regex("[0-9a-f]{64}")
private val pathPattern = Regex("/dev/[a-z0-9]+")
private val uuidPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val mountPattern = Regex("/Storage/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }
private fun JSONObject.number(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
private fun JSONObject.values(key: String, max: Int): List<String> {
    val array = getJSONArray(key)
    require(array.length() <= max)
    return List(array.length()) { i -> array.getString(i) }
}

private fun JSONObject.deletionReview(): RaidDeletionReview {
    val members = getJSONArray("members")
    require(members.length() <= 32)
    val drives = List(members.length()) { index ->
        val member = members.getJSONObject(index)
        RaidDeletionMember(member.getString("path").also { require(pathPattern.matches(it)) },
            member.getString("model"), member.getString("serial"), member.number("size_bytes"))
    }
    require(drives.map { it.path }.distinct().size == drives.size)
    val blockers = values("blockers", 64)
    val fingerprint = text("review_id").orEmpty()
    require(revisionPattern.matches(fingerprint) || fingerprint.isEmpty() && blockers.isNotEmpty())
    return RaidDeletionReview(getString("uuid").also { require(uuidPattern.matches(it)) },
        getString("name").also { require(it.isNotBlank() && it.length <= 256) },
        optString("profile"), getString("mount").also { require(mountPattern.matches(it)) }, values("mounts", 32),
        drives, number("total_bytes"), number("used_bytes"), number("snapshot_count"),
        values("dependencies", 64), blockers, fingerprint, number("subvolume_count"))
}

internal fun decodeProvisionReport(body: JSONObject, username: String): ProvisionState {
    require(body.getInt("version") == 1 && body.getString("account") == username)
    val drives = body.getJSONArray("drives")
    val jobs = body.getJSONArray("jobs")
    val arrays = body.optJSONArray("arrays") ?: JSONArray()
    require(drives.length() <= 64 && jobs.length() <= 24 && arrays.length() <= 8)
    val reviews = body.optJSONArray("deletion_candidates")
    val deletionReviews = if (reviews != null && reviews.length() <= 8) {
        // Ignore malformed optional reviews without masking unrelated storage readings.
        List(reviews.length()) { index -> runCatching { reviews.getJSONObject(index).deletionReview() }.getOrNull() }
            .filterNotNull()
    } else emptyList()
    val error = body.text("error")
    return ProvisionState(
        drives = List(drives.length()) { i ->
            val row = drives.getJSONObject(i)
            ProvisionDrive(row.getString("id").also { require(idPattern.matches(it)) },
                row.getString("device").also { require(pathPattern.matches(it)) },
                row.getString("model"), row.getString("serial"), row.getLong("bytes").also { require(it > 0) },
                row.values("signatures", 32), row.values("mounts", 12), row.values("reasons", 16),
                row.getString("revision").also { require(revisionPattern.matches(it)) })
        },
        jobs = List(jobs.length()) { i ->
            val row = jobs.getJSONObject(i)
            ProvisionJob(row.getString("id").also { require(idPattern.matches(it)) },
                row.getString("name"), row.getString("target"), row.getString("stage"), row.getString("status"),
                row.text("error"), row.number("finished"), row.text("uuid") ?: row.text("fsid"), row.number("total"),
                row.number("available"), row.text("data_path"), row.values("completed", 16),
                row.optBoolean("format_started"), operation = row.text("operation"),
                released = if (row.has("released")) row.values("released", 32) else emptyList())
        },
        deletionReviews = deletionReviews,
        fresh = error == null && body.getLong("at") > 0,
        loaded = true, error = error, account = username, serverAt = body.getLong("at"),
        arrays = List(arrays.length()) { index ->
            val array = arrays.getJSONObject(index)
            val counters = array.optJSONObject("device_errors")
            ProvisionArrayHealth(array.getString("uuid").also { require(uuidPattern.matches(it)) },
                array.getString("target").also { require(mountPattern.matches(it)) },
                array.text("status"), array.text("started"), array.number("progress")?.takeIf { it <= 100 },
                array.text("error_summary"), buildMap {
                    for (key in listOf("write_io_errs", "read_io_errs", "flush_io_errs", "corruption_errs", "generation_errs")) {
                        counters?.number(key)?.let { put(key, it) }
                    }
                })
        },
    )
}

internal class StorageProvisioning(
    context: Context,
    private val scope: CoroutineScope,
    private val pairing: Pairing,
    private val allowed: () -> Boolean,
) {
    private data class Pending(val id: String, val payload: String, val started: Long, val scrubAction: String? = null)

    private val app = context.applicationContext
    private val mutable = MutableStateFlow(ProvisionState())
    val state = mutable.asStateFlow()
    private val requests = Mutex()
    private var pending: Pending? = null
    private var lastReport = 0L
    private var advancedAt = 0L

    fun payload(): String? = pending?.takeIf { allowed() && SystemClock.elapsedRealtime() - it.started < 150_000 }?.payload

    fun discard() {
        pending = null
        mutable.update { it.copy(pendingAuthorization = false) }
    }

    fun submit(plan: ProvisionPlan): Boolean {
        val state = state.value
        if (!allowed() || pairing.ssh == null || !state.fresh || payload() != null ||
            SystemClock.elapsedRealtime() - advancedAt > 40_000 || state.jobs.any { it.status in setOf("queued", "running") } ||
            plan.drives.isEmpty() || plan.drives.any { it !in state.drives || !it.eligible }) return false
        val id = UUID.randomUUID().toString().replace("-", "")
        val encoded = plan.encode(id, state.serverAt)
        if (encoded.length !in 1..8192) return false
        pending = Pending(id, encoded, SystemClock.elapsedRealtime())
        mutable.update { it.copy(pendingAuthorization = true) }
        return true
    }

    fun submitDeletion(review: RaidDeletionReview, nameEntry: String, acknowledged: Boolean): Boolean {
        val state = state.value
        if (!allowed() || pairing.ssh == null || !state.fresh || state.pendingAuthorization ||
            SystemClock.elapsedRealtime() - advancedAt > 40_000 || state.jobs.any { it.status in setOf("queued", "running") } ||
            !review.confirmed(nameEntry, acknowledged) ||
            state.deletionReviews.singleOrNull { it.uuid == review.uuid } != review) return false
        val id = UUID.randomUUID().toString().replace("-", "")
        pending = Pending(id, review.encode(id, state.serverAt), SystemClock.elapsedRealtime())
        mutable.update { it.copy(pendingAuthorization = true) }
        return true
    }

    fun submitScrub(array: ProvisionArrayHealth, cancel: Boolean): Boolean {
        val state = state.value
        if (!allowed() || pairing.ssh == null || !state.fresh || payload() != null ||
            SystemClock.elapsedRealtime() - advancedAt > 40_000 || array !in state.arrays ||
            (array.status == "running") != cancel) return false
        val action = if (cancel) "cancel" else "start"
        val raw = JSONObject().put("scrub", action).put("uuid", array.uuid).put("target", array.target)
            .put("reviewed_at", state.serverAt).toString()
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
        pending = Pending(array.uuid, payload, SystemClock.elapsedRealtime(), action)
        mutable.update { it.copy(pendingAuthorization = true) }
        return true
    }

    fun refresh() {
        scope.launch { read() }
    }

    suspend fun observe() {
        while (true) {
            read()
            val interval = if (state.value.jobs.any { it.status in setOf("queued", "running") } || payload() != null)
                4_000L else 12_000L
            delay(interval)
        }
    }

    private suspend fun read() = requests.withLock {
        val username = pairing.ssh?.username
        if (!allowed() || username == null) {
            mutable.update { it.copy(fresh = false, loading = false, error = "Pinned SSH is required for storage provisioning.") }
            return@withLock
        }
        val attempt = SshConnectAttempt()
        mutable.update { it.copy(loading = true) }
        try {
            val report = withContext(Dispatchers.IO) {
                val raw = SshTransport(app).storageProvisionReport(pairing, attempt, allowed)
                decodeProvisionReport(JSONObject(raw), username)
            }
            if (!allowed()) return@withLock
            val elapsed = SystemClock.elapsedRealtime()
            if (report.serverAt != lastReport) {
                lastReport = report.serverAt
                advancedAt = elapsed
            }
            val request = pending
            if (payload() == null || request != null && when (request.scrubAction) {
                    "start" -> report.arrays.any { it.uuid == request.id && it.status == "running" }
                    "cancel" -> report.arrays.any { it.uuid == request.id && it.status != "running" }
                    else -> report.jobs.any { it.id == request.id }
                }) pending = null
            mutable.value = report.copy(fresh = report.fresh && elapsed - advancedAt <= 40_000,
                pendingAuthorization = pending != null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = when ((failure as? SshFailure)?.kind) {
                SshFailure.Kind.HOST_KEY -> "SSH host-key verification failed."
                SshFailure.Kind.NO_VPN, SshFailure.Kind.CONNECTION -> "The storage server could not be reached."
                SshFailure.Kind.AUTHENTICATION, SshFailure.Kind.KEY_MISSING -> "SSH authorization is unavailable."
                else -> "Storage provisioning is unavailable. Verify that the standalone helper enrolled this SSH account."
            }
            mutable.update { it.copy(fresh = false, loading = false, error = message) }
        } finally {
            attempt.close()
            mutable.update { it.copy(loading = false) }
        }
    }
}
