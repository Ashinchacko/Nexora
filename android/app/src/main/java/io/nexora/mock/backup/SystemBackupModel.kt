package io.nexora.mock.backup

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshBackupCommand
import io.nexora.mock.ssh.SshBackupAuthorizationFailure
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshTransport
import io.nexora.mock.ssh.SshUpdateUnavailable
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal data class BackupState(
    val report: BackupReport? = null,
    val jobs: BackupJobs? = null,
    val checked: Boolean = false,
    val error: String? = null,
    val transportError: String? = null,
    val submitting: Boolean = false,
    val repairNeeded: Boolean = false,
    val backgroundReady: Boolean = false,
    val backgroundRepair: Boolean = false,
    val backgroundJob: BackgroundBackupJob? = null,
    val backgroundNotice: String? = null,
    val waitingForServer: Boolean = false,
    val awaitingPassword: Boolean = false,
    val checkingSubmission: Boolean = false,
    val authenticating: Boolean = false,
) {
    val trackingBackground get() = backgroundJob?.active == true || checkingSubmission || authenticating

    val ui: BackupUi
        get() {
            val hasAccess = checked && jobs?.error == null && transportError == null && error == null
            val job = jobs?.job
            val legacyCreation = job?.operation in setOf("create", "run_backup", "run_sources")
            val busy = trackingBackground || submitting || jobs?.busy == true || job?.active == true ||
                report?.status in setOf("snapshot_running", "cleanup_running")
            val canOperate = hasAccess && !busy && job?.state != "unknown"
            val canCreate = backgroundReady && error == null && !busy
            val registered = report?.ui?.registeredBackups
            val health = report?.ui?.health.orEmpty().map { (name, value) ->
                val attempt = job?.started?.takeIf { checked && job.operation == "create" }
                name to when {
                    name == "Last snapshot attempt" && value == "Unavailable" && attempt != null ->
                        stampLabel.format(Instant.ofEpochMilli(attempt))
                    name == "Status" && checked && job?.active == true && job.operation == "create" ->
                        "Snapshot operation active"
                    else -> value
                }
            }
            return (report?.ui ?: BackupUi()).copy(
                health = health,
                loading = report == null && error == null,
                error = error,
                canManage = canOperate && report?.configured == true,
                canConfigure = canOperate && report?.filesystem == "btrfs" &&
                    report.status in setOf("not_configured", "unavailable"),
                canEditSettings = canOperate && report?.configured == true,
                canAttach = hasAccess && job?.active == true && !legacyCreation,
                canCreateSnapshot = canCreate && report?.configured == true,
                canRunBackups = canCreate && registered != null,
                canManageRegisteredSettings = canOperate && registered != null,
                canRepair = repairNeeded || backgroundRepair,
                helperStatus = if (backgroundRepair) backgroundNotice else transportError ?: jobs?.error
                    ?: if (backgroundReady) "Available" else null,
                busy = busy,
                backgroundJob = backgroundJob,
                backgroundStatus = when {
                    authenticating -> "Authenticating"
                    waitingForServer -> "Waiting for connection"
                    checkingSubmission && backgroundJob == null -> "Unconfirmed"
                    else -> backgroundJob?.label
                },
                backgroundNotice = backgroundNotice,
                awaitingPassword = awaitingPassword,
                result = if (submitting) "Submitting the backup request…"
                    else transportError ?: jobs?.error ?: job?.takeUnless { legacyCreation }?.result ?: report?.ui?.result,
            )
        }
}

internal class SystemBackupModel(application: Application) : AndroidViewModel(application) {
    private data class Access(val id: String, val pairing: Pairing, val allowed: () -> Boolean, val fetch: suspend () -> JSONObject)
    private val mutable = MutableStateFlow(BackupState())
    val state = mutable.asStateFlow()
    private val requests = Mutex()
    @Volatile private var access: Access? = null
    private var scope: Pair<String, Pairing>? = null
    private var attempt: SshConnectAttempt? = null
    private var refreshing = false
    private var requestedId: String? = null
    private var firstAbsentAt: Long? = null
    private var passwordChannel: Channel<CharArray>? = null
    private val receipts = application.getSharedPreferences("nexora_backup_requests", 0)
    var backupVisible: Boolean = false
        private set

    fun setBackupVisible(visible: Boolean) { backupVisible = visible }

    fun belongsTo(id: String, pairing: Pairing) = scope == (id to pairing)

    suspend fun observe(id: String, pairing: Pairing, allowed: () -> Boolean,
        fetch: suspend () -> JSONObject, interactive: () -> Boolean) {
        if (!belongsTo(id, pairing)) clear()
        scope = id to pairing
        val active = Access(id, pairing, allowed, fetch)
        access = active
        if (requestedId == null) {
            requestedId = receipts.getString(receiptKey(pairing), null)?.takeIf(backgroundBackupId::matches)
            if (requestedId != null && mutable.value.backgroundJob == null) {
                mutable.update { it.copy(checkingSubmission = true) }
            }
        }
        try {
            while (valid(active)) {
                requests.withLock { refresh(active, interactive() || mutable.value.jobs?.job?.active == true ||
                    mutable.value.trackingBackground) }
                val current = mutable.value
                val registeredActive = current.report?.ui?.registeredBackups.orEmpty().any { it.latest?.status == "running" }
                delay(if (current.jobs?.job?.active == true || registeredActive || current.trackingBackground) 4_000
                    else if (interactive()) 8_000 else 60_000)
            }
        } finally {
            if (access === active) {
                access = null
                passwordChannel?.cancel()
                attempt?.close()
                mutable.update { it.copy(checked = false, submitting = false, backgroundReady = false,
                    authenticating = false, awaitingPassword = false, waitingForServer = it.trackingBackground,
                    error = "Backup readings are stale until the server reconnects.") }
            }
        }
    }

    fun refresh() {
        val active = access ?: return
        if (refreshing) return
        refreshing = true
        viewModelScope.launch {
            try { requests.withLock { refresh(active, interactive = true) } }
            finally { refreshing = false }
        }
    }

    fun start(operation: BackupOperation) {
        val active = access ?: return
        val view = mutable.value.ui
        val allowed = when (operation) {
            BackupOperation.Configure -> view.canConfigure
            is BackupOperation.ApplySettings -> view.canEditSettings
            is BackupOperation.EditDescription -> view.canManage && view.snapshots.any { it.id == operation.id && it.canDelete }
            is BackupOperation.SetRetention -> view.canManage && view.snapshots.any { it.id == operation.id && it.canDelete }
            is BackupOperation.Delete -> view.canManage && operation.ids.isNotEmpty() &&
                operation.ids.all { id -> view.snapshots.any { it.id == id && it.canDelete } }
            is BackupOperation.Compare -> view.canManage && view.snapshots.any { it.id == operation.id }
            is BackupOperation.RegisteredJob -> (if (operation.verify) view.canManageRegisteredSettings else view.canRunBackups) &&
                view.registeredBackups.orEmpty().any {
                it.id == operation.id && it.latest?.status != "running" && (!operation.verify || !it.local && !it.discoverManaged)
            }
            is BackupOperation.RunSources -> view.canRunBackups && operation.ids.isNotEmpty() &&
                operation.ids.distinct().size == operation.ids.size && operation.ids.all { id ->
                    view.registeredBackups.orEmpty().any { it.id == id && !it.system && it.latest?.status != "running" }
                }
            is BackupOperation.ApplyRegisteredSettings -> view.canManageRegisteredSettings &&
                view.registeredBackups.orEmpty().any { it.id == operation.id && !it.discoverManaged }
            is BackupOperation.Create -> view.canCreateSnapshot
        }
        if (!valid(active) || !allowed) return
        if (operation.backgroundCreation) {
            startBackground(active, operation)
            return
        }
        mutable.update { it.copy(submitting = true) }
        viewModelScope.launch {
            requests.withLock {
                if (!valid(active)) return@withLock
                val payload = operation.payload()
                try {
                    val jobs = connect(active, SshBackupCommand.Start, payload)
                    if (valid(active)) mutable.update {
                        it.copy(jobs = jobs, submitting = false, checked = true, transportError = null)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (valid(active)) mutable.update {
                        it.copy(submitting = false, checked = false,
                            transportError = "The request result is unverified. Refresh the existing job before trying again.")
                    }
                } finally {
                    payload.fill(0)
                }
            }
        }
    }

    private fun receiptKey(pairing: Pairing): String =
        "${pairing.address}|${pairing.fingerprint}|${pairing.ssh?.username.orEmpty()}"

    fun providePassword(password: CharArray?) {
        val channel = passwordChannel
        if (password == null) channel?.cancel()
        else if (channel == null || channel.trySend(password).isFailure) password.fill('\u0000')
        mutable.update { it.copy(awaitingPassword = false) }
    }

    private fun startBackground(active: Access, operation: BackupOperation) {
        val identifier = UUID.randomUUID().toString().replace("-", "")
        val credentials = Channel<CharArray>(1, onUndeliveredElement = { it.fill('\u0000') })
        passwordChannel = credentials
        requestedId = identifier
        firstAbsentAt = null
        mutable.update { it.copy(backgroundJob = null, backgroundNotice = null, waitingForServer = false,
            authenticating = true, checkingSubmission = true) }
        viewModelScope.launch {
            val payload = operation.payload()
            try {
                requests.withLock {
                    if (!valid(active)) return@withLock
                    val saved = withContext(Dispatchers.IO) {
                        receipts.edit().putString(receiptKey(active.pairing), identifier).commit()
                    }
                    if (!saved) {
                        requestedId = null
                        mutable.update { it.copy(checkingSubmission = false,
                            backgroundNotice = "The backup request could not be saved on this device.") }
                        return@withLock
                    }
                    try {
                        val result = backgroundConnect(active, identifier, payload) {
                            if (!valid(active)) null else {
                                mutable.update { it.copy(awaitingPassword = true) }
                                try {
                                    runBlocking { withTimeoutOrNull(75_000) { credentials.receiveCatching().getOrNull() } }
                                } finally { mutable.update { it.copy(awaitingPassword = false) } }
                            }
                        }
                        if (valid(active)) applyBackgroundStatus(active, result, identifier)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (valid(active)) {
                            val message = when ((failure as? SshBackupAuthorizationFailure)?.kind) {
                                SshBackupAuthorizationFailure.Kind.CANCELLED -> "Administrator authorization was cancelled."
                                SshBackupAuthorizationFailure.Kind.REJECTED -> "The server rejected the administrator password or sudo access."
                                SshBackupAuthorizationFailure.Kind.UNAVAILABLE -> "The server did not present the expected sudo password prompt."
                                else -> "The submission is unconfirmed. Checking the saved operation ID."
                            }
                            mutable.update { it.copy(backgroundNotice = message) }
                            refreshBackground(active)
                        }
                    }
                }
            } finally {
                payload.fill(0)
                credentials.cancel()
                if (passwordChannel === credentials) {
                    passwordChannel = null
                    mutable.update { it.copy(authenticating = false, awaitingPassword = false) }
                }
            }
        }
    }

    private suspend fun backgroundConnect(
        active: Access, identifier: String?, payload: ByteArray? = null, prompt: () -> CharArray? = { null },
    ): BackgroundBackupStatus {
        val next = SshConnectAttempt()
        attempt = next
        return try {
            withContext(Dispatchers.IO) {
                val transport = SshTransport(getApplication())
                val body = if (payload == null) {
                    transport.backgroundBackupStatus(active.pairing, identifier, next, active.allowed)
                } else {
                    transport.backgroundBackupSubmit(active.pairing, requireNotNull(identifier), payload, next,
                        active.allowed, prompt)
                }
                BackgroundBackupStatus.decode(JSONObject(body), identifier)
            }
        } finally {
            next.close()
            if (attempt === next) attempt = null
        }
    }

    private suspend fun applyBackgroundStatus(active: Access, result: BackgroundBackupStatus, identifier: String?) {
        if (!valid(active)) return
        val before = mutable.value
        val job = result.job
        if (result.error != null && job == null) {
            mutable.update { it.copy(backgroundReady = false, backgroundNotice = result.error,
                backgroundRepair = result.error.contains("enroll", true) || result.error.contains("repair", true)) }
            return
        }
        if (job == null && identifier != null) {
            val elapsed = SystemClock.elapsedRealtime()
            val absent = firstAbsentAt ?: elapsed.also { firstAbsentAt = it }
            if (elapsed - absent < 7_000) {
                mutable.update { it.copy(backgroundReady = false, waitingForServer = false, checkingSubmission = true,
                    backgroundNotice = it.backgroundNotice ?: "Checking whether the server accepted the request.") }
                return
            }
        } else {
            firstAbsentAt = null
        }
        if (identifier != null && (job == null || !job.active)) {
            requestedId = null
            receipts.edit().remove(receiptKey(active.pairing)).apply()
        } else if (identifier == null && job?.active == true) {
            requestedId = job.id
            receipts.edit().putString(receiptKey(active.pairing), job.id).apply()
        }
        mutable.update {
            it.copy(backgroundReady = true, backgroundRepair = false, waitingForServer = false,
                checkingSubmission = false, backgroundJob = job ?: it.backgroundJob?.takeUnless { old -> old.active },
                backgroundNotice = when {
                    job != null -> result.error
                    identifier != null -> "The server found no active request for this ID. You can try again." +
                        it.backgroundNotice?.takeUnless { notice -> notice.startsWith("Checking ") }?.let { notice -> " $notice" }.orEmpty()
                    else -> it.backgroundNotice
                })
        }
        if (job?.success == true && before.backgroundJob != job) refreshReport(active)
    }

    private suspend fun refreshBackground(active: Access) {
        val identifier = requestedId
        try {
            applyBackgroundStatus(active, backgroundConnect(active, identifier), identifier)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (valid(active)) mutable.update {
                val repair = failure is SshUpdateUnavailable || failure is org.json.JSONException ||
                    failure is IllegalArgumentException
                it.copy(backgroundReady = false, backgroundRepair = repair,
                    waitingForServer = it.trackingBackground && !repair,
                    backgroundNotice = if (repair) "The background backup helper is missing or outdated. Repair it on the server."
                        else if (failure is SshFailure && failure.kind == SshFailure.Kind.HOST_KEY) "SSH host-key verification failed."
                        else it.backgroundNotice ?: "Backup job status could not be refreshed over SSH.")
            }
        }
    }

    private suspend fun refreshReport(active: Access) {
        if (!valid(active)) return
        try {
            val report = BackupReport.decode(active.fetch())
            if (valid(active)) mutable.update { it.copy(report = report, error = null) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (valid(active)) mutable.update {
                it.copy(error = if ((failure as? ApiFailure)?.status == 404) "This server does not support System Backup yet."
                    else "System Backup information could not be refreshed. Cached readings may be stale.")
            }
        }
    }

    private suspend fun refresh(active: Access, interactive: Boolean) {
        refreshReport(active)
        if (!interactive || !valid(active) || active.pairing.ssh == null) return
        refreshBackground(active)
        val before = mutable.value.jobs?.job
        try {
            val jobs = connect(active, SshBackupCommand.Status)
            if (valid(active)) mutable.update {
                val retained = if (jobs.job == null && jobs.error != null) jobs.copy(job = it.jobs?.job) else jobs
                it.copy(jobs = retained, checked = true, transportError = null,
                    repairNeeded = jobs.error?.let { text -> text.startsWith("Enroll ") || text.startsWith("Backup runtime") ||
                        text.contains("prerequisites") } == true)
            }
            if (jobs.job?.success == true && jobs.job != before && valid(active)) {
                val report = BackupReport.decode(active.fetch())
                if (valid(active)) mutable.update { it.copy(report = report, error = null) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (valid(active)) mutable.update {
                it.copy(checked = false, repairNeeded = failure is SshUpdateUnavailable, transportError = when (failure) {
                    is SshUpdateUnavailable -> if (failure.missing) "The backup SSH helper is missing on the server."
                        else "The backup SSH helper did not return status. Check its installation and enrollment."
                    is SshFailure -> if (failure.kind == SshFailure.Kind.HOST_KEY) "SSH host-key verification failed."
                        else "Backup job state could not be verified over SSH."
                    else -> "Backup job state could not be verified."
                })
            }
        }
    }

    private fun valid(active: Access) = active === access && active.allowed()

    private suspend fun connect(active: Access, command: SshBackupCommand, payload: ByteArray? = null): BackupJobs {
        val next = SshConnectAttempt()
        attempt = next
        return try {
            val job = withContext(Dispatchers.IO) {
                val body = SshTransport(getApplication()).backupRequest(active.pairing, command, next, payload, active.allowed)
                BackupJobs.decode(JSONObject(body))
            }
            check(valid(active))
            job
        } finally {
            next.close()
            if (attempt === next) attempt = null
        }
    }

    fun clear() {
        access = null
        scope = null
        backupVisible = false
        requestedId = null
        firstAbsentAt = null
        passwordChannel?.cancel()
        passwordChannel = null
        attempt?.close()
        mutable.value = BackupState()
    }

    override fun onCleared() = clear()
}
