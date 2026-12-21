package io.nexora.mock.raid.provision

import android.content.Context
import android.os.SystemClock
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshBackupAuthorizationFailure
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.Base64

internal data class ProvisionDrive(
    val id: String, val device: String, val model: String, val serial: String, val bytes: Long,
    val signatures: List<String>, val mounts: List<String>, val reasons: List<String>, val revision: String,
) {
    val eligible get() = mounts.isEmpty() && reasons.isEmpty()
    val canWipe get() = eligible && signatures.isNotEmpty()
}

internal data class ProvisionJob(
    val id: String, val name: String, val target: String, val stage: String, val status: String,
    val error: String?, val finished: Long?, val fsid: String?, val total: Long?, val available: Long?,
    val dataPath: String? = null, val completed: List<String> = emptyList(), val formatStarted: Boolean = false,
    val operation: String? = null, val released: List<String> = emptyList(),
) {
    val isDeletion get() = operation == "delete"
    val isStorageRemoval get() = operation == "remove"
    val isWipe get() = operation == "wipe"
    val isScrub get() = operation == "scrub"
}

internal data class RaidDeletionMember(val path: String, val model: String, val serial: String, val sizeBytes: Long? = null)

internal data class RaidDeletionReview(
    val uuid: String, val name: String, val profile: String, val mount: String, val mounts: List<String>,
    val members: List<RaidDeletionMember>, val totalBytes: Long?, val usedBytes: Long?, val snapshotCount: Long?,
    val dependencies: List<String>, val blockers: List<String>, val reviewId: String,
    val subvolumeCount: Long? = null, val inspectionTicket: String? = null,
    val startupMounts: List<String> = emptyList(),
) {
    val standalone get() = profile == "single"
    val ready get() = revisionPattern.matches(reviewId) && blockers.isEmpty() && mount in mounts &&
        validProvisionDriveCount(profile, members.size) &&
        members.all { it.serial.isNotBlank() } && totalBytes != null && totalBytes > 0 &&
        usedBytes != null && usedBytes <= totalBytes && snapshotCount != null

    fun confirmed(nameEntry: String, acknowledged: Boolean): Boolean =
        ready && acknowledged && nameEntry == name

    fun encode(id: String, serverAt: Long): String {
        require(ready) { "A verified, unblocked deletion review is required." }
        val action = if (inspectionTicket != null) "delete_storage" else if (standalone) "remove" else "delete"
        val body = JSONObject().put("id", id).put(action, uuid).put("review", reviewId)
            .put("reviewed_at", serverAt).put("confirm", name)
        inspectionTicket?.let { body.put("ticket", it) }
        return encodeStorageRequest(body)
    }
}

internal data class ProvisionArrayHealth(
    val uuid: String, val target: String, val status: String?, val started: String?,
    val progress: Long?, val errorSummary: String?, val deviceErrors: Map<String, Long>,
)

internal fun validProvisionDriveCount(profile: String, count: Int): Boolean =
    count in 1..16 && when (profile) {
        "single" -> count == 1
        "raid0" -> true
        "raid1" -> count >= 2
        "raid10" -> count >= 3
        else -> false
    }

internal data class ProvisionPlan(
    val profile: String, val name: String, val drives: List<ProvisionDrive>,
    val erase: Boolean, val confirmation: String,
) {
    val confirmed get() = validProvisionName(name) && confirmation == name &&
        validProvisionDriveCount(profile, drives.size) &&
        drives.map { it.id }.distinct().size == drives.size &&
        drives.all { it.eligible && (erase || it.signatures.isEmpty()) }

    fun encode(id: String, serverAt: Long): String {
        require(confirmed)
        val devices = drives.map {
            JSONObject().put("id", it.id).put("revision", it.revision)
        }
        val body = JSONObject().put("id", id).put("name", name).put("profile", profile)
            .put("drives", JSONArray(devices)).put("erase", erase).put("confirm", confirmation)
            .put("reviewed_at", serverAt).toString()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray(Charsets.UTF_8))
    }
}

internal data class ProvisionState(
    val drives: List<ProvisionDrive> = emptyList(), val jobs: List<ProvisionJob> = emptyList(),
    val fresh: Boolean = false, val loading: Boolean = false, val error: String? = null,
    val loaded: Boolean = false, val authBackground: Boolean = false, val wipeDrive: Boolean = false,
    val removeStandalone: Boolean = false,
    val deletionPreflightAvailable: Boolean = false,
    val verifiedDeletion: RaidDeletionReview? = null, val inspectingDeletion: Boolean = false,
    val deletionError: String? = null,
    val account: String? = null, val serverAt: Long = 0L,
    val arrays: List<ProvisionArrayHealth> = emptyList(),
    val deletionReviews: List<RaidDeletionReview> = emptyList(),
    val unavailableNames: Set<String> = emptySet(),
    val authorizing: Boolean = false, val awaitingPassword: Boolean = false,
    val awaitingReceipt: Boolean = false, val trackedJobId: String? = null, val authorizationNotice: String? = null,
) {
    val pendingAuthorization get() = authorizing || awaitingReceipt
    val authorizationAvailable get() = authBackground && fresh && account != null && !pendingAuthorization &&
        jobs.none { it.status in setOf("queued", "running") }
}

private val storageNamePattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
internal fun validProvisionName(name: String): Boolean =
    storageNamePattern.matches(name) && !name.equals("General_Storage", ignoreCase = true) &&
        !name.equals("main", ignoreCase = true)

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

private fun encodeStorageRequest(body: JSONObject): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(body.toString().toByteArray(Charsets.UTF_8))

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
        values("dependencies", 64), blockers, fingerprint, number("subvolume_count"),
        startupMounts = if (has("fstab_mounts")) values("fstab_mounts", 32) else emptyList())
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
        authBackground = body.opt("auth_background") == true,
        wipeDrive = body.opt("wipe_drive") == true,
        removeStandalone = body.opt("remove_standalone") == true,
        deletionPreflightAvailable = body.opt("deletion_preflight") == true,
        unavailableNames = body.optJSONArray("unavailable_names")?.takeIf { it.length() <= 512 }?.let { values ->
            List(values.length()) { values.optString(it) }.filter(storageNamePattern::matches).toSet()
        }.orEmpty(),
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
    private data class Receipt(val id: String, val reviewedAt: Long)
    private class Authorization {
        val attempt = SshConnectAttempt()
        val credentials = Channel<CharArray>(1, onUndeliveredElement = { it.fill('\u0000') })
    }

    private val app = context.applicationContext
    private val mutable = MutableStateFlow(ProvisionState())
    val state = mutable.asStateFlow()
    private val requests = Mutex()
    private val receipts = app.getSharedPreferences("nexora_storage_receipts", Context.MODE_PRIVATE)
    private val receiptKey = "${pairing.address}|${pairing.fingerprint}|${pairing.ssh?.username.orEmpty()}"
    private var receipt: Receipt? = null
    private var loadedReceipt = false
    @Volatile private var authorization: Authorization? = null
    private var lastReport = 0L
    private var advancedAt = 0L
    private var inspectedAt = 0L

    fun submit(plan: ProvisionPlan): Boolean {
        val current = state.value
        if (!ready(current) || !plan.confirmed || plan.drives.any { it !in current.drives } ||
            current.unavailableNames.any { it.equals(plan.name, ignoreCase = true) }) return false
        val id = newId()
        return authorize(Receipt(id, current.serverAt), plan.encode(id, current.serverAt))
    }

    fun clearDeletionInspection() {
        if (state.value.inspectingDeletion) leaveStorage()
        mutable.update { it.copy(verifiedDeletion = null, deletionError = null) }
    }

    fun inspectDeletion(preliminary: RaidDeletionReview) {
        val current = state.value
        if (!ready(current) || !current.deletionPreflightAvailable ||
            !uuidPattern.matches(preliminary.uuid) || !mountPattern.matches(preliminary.mount) ||
            authorization != null) return
        val exchange = Authorization()
        authorization = exchange
        mutable.update { it.copy(authorizing = true, inspectingDeletion = true, verifiedDeletion = null, deletionError = null) }
        scope.launch {
            try {
                val payload = encodeStorageRequest(JSONObject().put("inspect_delete", preliminary.uuid))
                val response = JSONObject(exchangeWithServer(payload, exchange))
                val row = response.getJSONObject("review")
                require(row.getString("uuid") == preliminary.uuid)
                val proof = if (row.has("mount")) row.deletionReview() else preliminary.copy(
                    blockers = row.values("blockers", 64), reviewId = "",
                )
                require(proof.standalone == preliminary.standalone && proof.mount == preliminary.mount)
                val ticket = response.text("ticket")?.also { require(idPattern.matches(it)) }
                require((ticket != null) == proof.ready)
                if (authorization === exchange) {
                    inspectedAt = SystemClock.elapsedRealtime()
                    mutable.update { it.copy(verifiedDeletion = proof.copy(inspectionTicket = ticket)) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (authorization === exchange) {
                    val message = if ((failure as? SshBackupAuthorizationFailure)?.kind ==
                        SshBackupAuthorizationFailure.Kind.CANCELLED) "Inspection cancelled."
                    else "Nexora could not verify whether this storage is safe to remove. Please retry."
                    mutable.update { it.copy(deletionError = message) }
                }
            } finally {
                closeAuthorization(exchange)
            }
        }
    }

    fun submitVerifiedDeletion(review: RaidDeletionReview) {
        val current = state.value
        if (!ready(current) || !current.deletionPreflightAvailable || !review.ready ||
            review.inspectionTicket == null || review != current.verifiedDeletion ||
            SystemClock.elapsedRealtime() - inspectedAt >= 170_000L) {
            mutable.update { it.copy(verifiedDeletion = null, deletionError = "The inspection expired or storage changed. Check it again.") }
            return
        }
        val id = newId()
        if (authorize(Receipt(id, current.serverAt), review.encode(id, current.serverAt))) {
            mutable.update { it.copy(verifiedDeletion = null) }
        }
    }

    fun submitWipe(drive: ProvisionDrive, confirmation: String): Boolean {
        val current = state.value
        if (!ready(current) || !current.wipeDrive || !drive.canWipe ||
            confirmation != drive.device || drive !in current.drives) return false
        val id = newId()
        val raw = JSONObject().put("id", id)
            .put("wipe", JSONObject().put("id", drive.id).put("revision", drive.revision))
            .put("confirm", confirmation).put("reviewed_at", current.serverAt).toString()
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
        return authorize(Receipt(id, current.serverAt), payload)
    }

    fun submitScrub(array: ProvisionArrayHealth, cancel: Boolean): Boolean {
        val current = state.value
        if (!ready(current) || array !in current.arrays || (array.status == "running") != cancel) return false
        val action = if (cancel) "cancel" else "start"
        val id = newId()
        val raw = JSONObject().put("id", id).put("scrub", action).put("uuid", array.uuid).put("target", array.target)
            .put("reviewed_at", current.serverAt).toString()
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
        return authorize(Receipt(id, current.serverAt), payload)
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "")

    private fun ready(current: ProvisionState): Boolean =
        allowed() && pairing.ssh != null && current.authorizationAvailable &&
            SystemClock.elapsedRealtime() - advancedAt <= 40_000

    private fun authorize(request: Receipt, payload: String): Boolean {
        if (authorization != null || payload.length !in 1..8192) return false
        val exchange = Authorization()
        authorization = exchange
        mutable.update { it.copy(authorizing = true, authorizationNotice = null, trackedJobId = request.id) }
        scope.launch {
            var notice: String? = null
            try {
                // Persist only the operation ID and review timestamp before dispatch, so an
                // uncertain connection can never cause an automatic retry.
                val saved = withContext(Dispatchers.IO) {
                    receipts.edit().putString(receiptKey, "${request.id}:${request.reviewedAt}").commit()
                }
                if (!saved) {
                    notice = "The operation ID could not be saved. No storage request was sent."
                    return@launch
                }
                receipt = request
                mutable.update { it.copy(awaitingReceipt = true) }
                val body = exchangeWithServer(payload, exchange)
                val response = JSONObject(body)
                require(response.getString("id") == request.id && response.getString("status") in
                    setOf("queued", "running", "succeeded", "failed", "interrupted", "partial"))
                notice = "Storage request accepted. Checking its recorded result."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                notice = when ((failure as? SshBackupAuthorizationFailure)?.kind) {
                    SshBackupAuthorizationFailure.Kind.CANCELLED -> "Authorization was cancelled. Checking for the original request."
                    SshBackupAuthorizationFailure.Kind.REJECTED -> "Authorization or storage validation failed. Checking the original request."
                    SshBackupAuthorizationFailure.Kind.UNAVAILABLE -> "The server’s secure storage authorization is unavailable."
                    else -> "The submission is unconfirmed. Checking the saved operation ID."
                }
            } finally {
                closeAuthorization(exchange, notice)
            }
            refresh()
        }
        return true
    }

    private suspend fun exchangeWithServer(payload: String, exchange: Authorization): String {
        val active = { authorization === exchange && allowed() }
        return withContext(Dispatchers.IO) {
            SshTransport(app).storageProvisionSubmit(pairing, payload, exchange.attempt, active) {
                if (!active()) null else {
                    mutable.update { it.copy(awaitingPassword = true) }
                    try {
                        runBlocking { withTimeoutOrNull(75_000) { exchange.credentials.receiveCatching().getOrNull() } }
                    } finally {
                        if (authorization === exchange) mutable.update { it.copy(awaitingPassword = false) }
                    }
                }
            }
        }
    }

    private fun closeAuthorization(exchange: Authorization, notice: String? = null) {
        exchange.credentials.cancel()
        exchange.attempt.close()
        if (authorization === exchange) {
            authorization = null
            mutable.update { it.copy(authorizing = false, awaitingPassword = false, inspectingDeletion = false,
                authorizationNotice = notice ?: it.authorizationNotice) }
        }
    }

    fun providePassword(password: CharArray?) {
        val channel = authorization?.credentials
        if (password == null) channel?.cancel()
        else if (channel == null || channel.trySend(password).isFailure) password.fill('\u0000')
        mutable.update { it.copy(awaitingPassword = false) }
    }

    fun leaveStorage() {
        val exchange = authorization ?: return
        authorization = null
        exchange.credentials.cancel()
        exchange.attempt.close()
        mutable.update { it.copy(authorizing = false, awaitingPassword = false, inspectingDeletion = false,
            verifiedDeletion = null) }
    }

    private suspend fun loadReceipt() {
        if (loadedReceipt) return
        val raw = withContext(Dispatchers.IO) { receipts.getString(receiptKey, null) }
        val parts = raw?.split(':', limit = 2)
        val id = parts?.getOrNull(0)?.takeIf(idPattern::matches)
        val reviewedAt = parts?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }
        if (id != null && reviewedAt != null) {
            receipt = Receipt(id, reviewedAt)
            mutable.update { it.copy(trackedJobId = id, awaitingReceipt = true) }
        }
        loadedReceipt = true
    }

    fun refresh() {
        scope.launch { read() }
    }

    suspend fun observe() {
        while (true) {
            read()
            val interval = if (state.value.jobs.any { it.status in setOf("queued", "running") } ||
                state.value.pendingAuthorization) 4_000L else 12_000L
            delay(interval)
        }
    }

    private suspend fun read() = requests.withLock {
        loadReceipt()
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
            val saved = receipt
            val tracked = saved?.let { value -> report.jobs.firstOrNull { it.id == value.id } }
            val absent = saved != null && tracked == null && report.fresh &&
                report.serverAt - saved.reviewedAt > 180_000L && authorization == null
            if (tracked != null && tracked.status !in setOf("queued", "running") || absent) {
                receipt = null
                receipts.edit().remove(receiptKey).apply()
            }
            mutable.update { previous ->
                report.copy(fresh = report.fresh && elapsed - advancedAt <= 40_000,
                    authorizing = previous.authorizing, awaitingPassword = previous.awaitingPassword,
                    verifiedDeletion = previous.verifiedDeletion, inspectingDeletion = previous.inspectingDeletion,
                    deletionError = previous.deletionError,
                    awaitingReceipt = receipt != null && tracked == null, trackedJobId = previous.trackedJobId,
                    authorizationNotice = when {
                        tracked != null -> null
                        absent -> "The review expired and the server found no recorded request for this operation ID."
                        else -> previous.authorizationNotice
                    })
            }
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
