package io.nexora.mock.backup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshBackupCommand
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshTransport
import io.nexora.mock.ssh.SshUpdateUnavailable
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import kotlinx.coroutines.*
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
) {
    val ui: BackupUi
        get() {
            val hasAccess = checked && jobs?.error == null && transportError == null && error == null
            val job = jobs?.job
            val busy = submitting || jobs?.busy == true || job?.active == true ||
                report?.status in setOf("snapshot_running", "cleanup_running")
            val canOperate = hasAccess && !busy && job?.state != "unknown"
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
                canAttach = hasAccess && job?.active == true,
                canRunBackups = canOperate && registered != null,
                canManageRegisteredSettings = canOperate && registered != null,
                canRepair = repairNeeded,
                helperStatus = transportError ?: jobs?.error ?: if (checked) "Available" else null,
                busy = busy,
                result = if (submitting) "Submitting the backup request…"
                    else transportError ?: jobs?.error ?: job?.result ?: report?.ui?.result,
            )
        }
}

internal class SystemBackupModel(application: Application) : AndroidViewModel(application) {
    private data class Access(val id: String, val pairing: Pairing, val allowed: () -> Boolean, val fetch: suspend () -> JSONObject)
    private val mutable = MutableStateFlow(BackupState())
    val state = mutable.asStateFlow()
    private val requests = Mutex()
    private var access: Access? = null
    private var scope: Pair<String, Pairing>? = null
    private var attempt: SshConnectAttempt? = null
    private var refreshing = false

    fun belongsTo(id: String, pairing: Pairing) = scope == (id to pairing)

    suspend fun observe(id: String, pairing: Pairing, allowed: () -> Boolean,
        fetch: suspend () -> JSONObject, interactive: () -> Boolean) {
        if (!belongsTo(id, pairing)) clear()
        scope = id to pairing
        val active = Access(id, pairing, allowed, fetch)
        access = active
        try {
            while (valid(active)) {
                requests.withLock { refresh(active, interactive() || mutable.value.jobs?.job?.active == true) }
                val current = mutable.value
                val registeredActive = current.report?.ui?.registeredBackups.orEmpty().any { it.latest?.status == "running" }
                delay(if (current.jobs?.job?.active == true || registeredActive) 4_000 else if (interactive()) 8_000 else 60_000)
            }
        } finally {
            if (access === active) {
                access = null
                attempt?.close()
                mutable.update { it.copy(checked = false, submitting = false, error = "Backup readings are stale until the server reconnects.") }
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
            is BackupOperation.RegisteredJob -> view.canRunBackups && view.registeredBackups.orEmpty().any {
                it.id == operation.id && it.latest?.status != "running" && (!operation.verify || !it.local && !it.discoverManaged)
            }
            is BackupOperation.RunSources -> view.canRunBackups && operation.ids.isNotEmpty() &&
                operation.ids.distinct().size == operation.ids.size && operation.ids.all { id ->
                    view.registeredBackups.orEmpty().any { it.id == id && !it.system && it.latest?.status != "running" }
                }
            is BackupOperation.ApplyRegisteredSettings -> view.canManageRegisteredSettings &&
                view.registeredBackups.orEmpty().any { it.id == operation.id && !it.discoverManaged }
            is BackupOperation.Create -> view.canManage
        }
        if (!valid(active) || !allowed) return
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

    private suspend fun refresh(active: Access, interactive: Boolean) {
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
        if (!interactive || !valid(active) || active.pairing.ssh == null) return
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
        attempt?.close()
        mutable.value = BackupState()
    }

    override fun onCleared() = clear()
}
