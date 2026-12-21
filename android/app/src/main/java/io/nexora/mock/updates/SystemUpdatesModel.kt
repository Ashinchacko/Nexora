package io.nexora.mock.updates

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshBackupAuthorizationFailure
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshTransport
import io.nexora.mock.ssh.SshUpdateUnavailable
import java.util.UUID
import kotlinx.coroutines.CancellationException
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
import org.json.JSONObject

internal class SystemUpdatesModel(application: Application) : AndroidViewModel(application) {
    internal data class Access(
        val sessionId: String,
        val pairing: Pairing,
        val allowed: () -> Boolean,
        val packages: suspend (Boolean) -> JSONObject,
    )

    private val mutableState = MutableStateFlow(SystemUpdatesState())
    val state = mutableState.asStateFlow()
    private val requestLock = Mutex()
    private var access: Access? = null
    private var identity: Pair<String, Pairing>? = null
    private var sshVerified = false
    private var lastRefreshedJob: String? = null
    private var attempt: SshConnectAttempt? = null
    private var submitting = false
    private var passwordChannel: Channel<CharArray>? = null
    private val receipts = application.getSharedPreferences("nexora_update_receipts", 0)

    fun belongsTo(sessionId: String, pairing: Pairing) = identity == (sessionId to pairing)

    fun bind(value: Access) {
        val active = value.sessionId to value.pairing
        if (active != identity) {
            clear()
            identity = active
        }
        access = value
        mutableState.update {
            it.copy(sshConfigured = value.pairing.ssh != null, connection = UpdateConnection.Reconnecting)
        }
    }

    fun offline() {
        access = null
        submitting = false
        passwordChannel?.cancel()
        attempt?.close()
        sshVerified = false
        mutableState.update {
            it.copy(connection = UpdateConnection.Offline, canStart = false, checking = false,
                awaitingPassword = false, authorizing = false)
        }
    }

    fun clear() {
        offline()
        identity = null
        lastRefreshedJob = null
        mutableState.value = SystemUpdatesState()
    }

    suspend fun observe() {
        var interval = 2_000L
        while (true) {
            val current = access ?: return
            requestLock.withLock { read(current, check = false) }
            val found = state.value
            interval = if (found.connection != UpdateConnection.Online ||
                current.pairing.ssh != null && !sshVerified) (interval * 2).coerceAtMost(60_000L)
            else when {
                found.checking -> 2_000L
                found.job?.status == UpdateJobStatus.Active || found.jobBusy -> 8_000L
                else -> 60_000L
            }
            delay(interval)
        }
    }

    fun refresh() {
        val current = access ?: return
        if (!current.allowed() || state.value.checking) return
        mutableState.update { it.copy(checking = true, canStart = false) }
        viewModelScope.launch { requestLock.withLock { read(current, check = true) } }
    }

    fun start(restorePoint: Boolean = false) {
        val current = access ?: return
        if (!current.allowed() || !state.value.canStart || !sshVerified || submitting) return
        authorize(current, UUID.randomUUID().toString().replace("-", ""), restorePoint, null)
    }

    fun respond(promptId: String, answer: String) {
        val current = access ?: return
        val job = state.value.job ?: return
        val prompt = job.prompt ?: return
        if (!valid(current) || !sshVerified || submitting || prompt.id != promptId ||
            state.value.connection != UpdateConnection.Online || answer.length > 120) return
        authorize(current, job.id, false, promptId to answer)
    }

    fun providePassword(password: CharArray?) {
        val channel = passwordChannel
        if (password == null) channel?.cancel()
        else if (channel?.trySend(password)?.isSuccess != true) password.fill('\u0000')
        mutableState.update { it.copy(awaitingPassword = false) }
    }

    private fun authorize(current: Access, id: String, restorePoint: Boolean, response: Pair<String, String>?) {
        submitting = true
        val credentials = Channel<CharArray>(1, onUndeliveredElement = { it.fill('\u0000') })
        passwordChannel = credentials
        mutableState.update { it.copy(canStart = false, jobError = null, authorizing = true) }
        viewModelScope.launch {
            try {
                requestLock.withLock {
                    if (!valid(current)) return@withLock
                    try {
                        if (response == null) {
                            val saved = withContext(Dispatchers.IO) {
                                receipts.edit().putString(receiptKey(current), id).commit()
                            }
                            if (!saved) {
                                mutableState.update { it.copy(jobError = "The update request could not be saved on this device.") }
                                return@withLock
                            }
                        }
                        val result = ssh(current) { transport, connecting ->
                            transport.backgroundUpdateAuthorize(current.pairing, id, restorePoint, response,
                                connecting, current.allowed) {
                                if (!valid(current)) null else {
                                    mutableState.update { it.copy(awaitingPassword = true) }
                                    try {
                                        runBlocking { withTimeoutOrNull(75_000) { credentials.receiveCatching().getOrNull() } }
                                    } finally {
                                        mutableState.update { it.copy(awaitingPassword = false) }
                                    }
                                }
                            }
                        }
                        if (valid(current)) publishJobs(result)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (valid(current)) mutableState.update { it.copy(jobError = sshMessage(failure)) }
                    }
                    if (valid(current)) submitting = false
                    read(current, check = false, preserveStartError = true)
                }
            } finally {
                credentials.cancel()
                if (passwordChannel === credentials) {
                    passwordChannel = null
                    if (valid(current)) submitting = false
                    mutableState.update { it.copy(authorizing = false, awaitingPassword = false, canStart = canStart(it)) }
                }
            }
        }
    }

    private fun receiptKey(current: Access): String =
        "${current.pairing.address}|${current.pairing.fingerprint}|${current.pairing.ssh?.username.orEmpty()}"

    private suspend fun read(current: Access, check: Boolean, preserveStartError: Boolean = false) {
        if (!valid(current)) return
        readPackages(current, check)
        if (!valid(current) || current.pairing.ssh == null) return
        val jobs = try {
            val key = receiptKey(current)
            val requested = receipts.getString(key, null)
            val reported = updateStatus(current, requested)
            if (requested != null && reported.error == null && !reported.busy) {
                receipts.edit().remove(key).apply()
                if (reported.latest == null) updateStatus(current, null) else reported
            } else reported
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            sshVerified = false
            if (valid(current)) mutableState.update {
                it.copy(canStart = false, jobError = sshMessage(failure),
                    connection = if (failure is SshFailure && failure.kind in setOf(
                            SshFailure.Kind.NO_VPN, SshFailure.Kind.CONNECTION,
                        )) UpdateConnection.Reconnecting else it.connection)
            }
            return
        }
        if (!valid(current)) return
        publishJobs(jobs, state.value.jobError.takeIf { preserveStartError })
        val completed = jobs.history.firstOrNull()?.takeIf { it.status == UpdateJobStatus.Completed }
        if (completed != null && completed.id != lastRefreshedJob && readPackages(current, check = true)) {
            lastRefreshedJob = completed.id
        }
    }

    private suspend fun readPackages(current: Access, check: Boolean): Boolean {
        try {
            val result = UpdateCheck.decode(current.packages(check))
            setCheck(result, current)
            return result.error == null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (valid(current)) mutableState.update {
                val status = (failure as? ApiFailure)?.status
                it.copy(checking = false, canStart = false,
                    connection = if (status == 0) UpdateConnection.Offline else UpdateConnection.Online,
                    checkError = if (status == 404) "This server does not support System Updates yet."
                    else "Package update information could not be refreshed.")
            }
            return false
        }
    }

    private fun valid(current: Access) = current === access && current.allowed()

    private fun setCheck(result: UpdateCheck, current: Access) {
        if (!valid(current)) return
        mutableState.update {
            val next = it.copy(snapshot = result.snapshot ?: it.snapshot, checking = result.checking,
                checkError = result.error, connection = UpdateConnection.Online)
            next.copy(canStart = canStart(next))
        }
    }

    private fun publishJobs(jobs: UpdateJobs, previousError: String? = null) {
        sshVerified = jobs.error == null && jobs.protocol == 1
        mutableState.update {
            val missing = if (jobs.error == null && it.job?.status == UpdateJobStatus.Active) {
                it.job.copy(status = UpdateJobStatus.Unknown, stage = null)
            } else it.job
            val next = it.copy(job = jobs.latest ?: missing,
                history = jobs.history.takeUnless { entries -> entries.isEmpty() && jobs.error != null } ?: it.history,
                jobBusy = jobs.busy, jobError = jobs.error ?: previousError ?:
                    "Repair System Updates on the server to enable persistent upgrades.".takeIf { jobs.protocol != 1 })
            next.copy(canStart = canStart(next))
        }
    }

    private fun canStart(state: SystemUpdatesState) =
        sshVerified && state.connection == UpdateConnection.Online && state.checkError == null && !state.checking &&
            !submitting &&
            !state.jobBusy && state.job?.status != UpdateJobStatus.Active && state.job?.status != UpdateJobStatus.Unknown &&
            state.snapshot?.packages?.isNotEmpty() == true

    private suspend fun updateStatus(current: Access, id: String?) = ssh(current) { transport, connecting ->
        transport.backgroundUpdateStatus(current.pairing, id, connecting, current.allowed)
    }

    private suspend fun ssh(
        current: Access, request: (SshTransport, SshConnectAttempt) -> String,
    ): UpdateJobs {
        val connecting = SshConnectAttempt()
        attempt = connecting
        return try {
            val result = withContext(Dispatchers.IO) {
                val body = request(SshTransport(getApplication()), connecting)
                UpdateJobs.decode(JSONObject(body))
            }
            check(valid(current))
            result
        } finally {
            connecting.close()
            if (attempt === connecting) attempt = null
        }
    }

    private fun sshMessage(failure: Exception): String = when (failure) {
        is SshBackupAuthorizationFailure -> when (failure.kind) {
            SshBackupAuthorizationFailure.Kind.CANCELLED -> "Administrator authentication was cancelled."
            SshBackupAuthorizationFailure.Kind.REJECTED -> "The server rejected the administrator password or sudo authorization."
            SshBackupAuthorizationFailure.Kind.UNAVAILABLE -> "The server did not present the expected sudo password prompt."
            SshBackupAuthorizationFailure.Kind.UNCONFIRMED -> "The update request is unconfirmed. Checking the original operation."
        }
        is SshUpdateUnavailable -> if (failure.missing) "Install the Nexora System Updates helper on Arch."
            else "The SSH helper returned no update status. Refresh before starting another update."
        is SshFailure -> when (failure.kind) {
            SshFailure.Kind.NO_VPN, SshFailure.Kind.CONNECTION -> "The update session could not be reached."
            SshFailure.Kind.HOST_KEY -> "SSH host-key verification failed."
            SshFailure.Kind.KEY_MISSING -> "The device SSH key is missing."
            SshFailure.Kind.AUTHENTICATION -> "The server did not authorize this device’s SSH key."
        }
        else -> "The server could not verify the update job state."
    }

    override fun onCleared() = clear()
}
