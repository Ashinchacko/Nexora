package io.nexora.mock.terminal

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nexora.mock.auth.Pairing
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshFailure
import io.nexora.mock.ssh.SshStage
import io.nexora.mock.ssh.SshTransport
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class TerminalStatus(val label: String) {
    Ready("Ready to connect"), Connecting("Connecting"), Verifying("Verifying server identity"),
    Authenticating("Authenticating"), Connected("Connected"), Disconnected("Disconnected"),
    Lost("Connection closed"), NoVpn("NetBird disconnected"), HostKey("SSH host-key verification failed"),
    NoKey("Device SSH key missing"), Unauthorized("Device public key not authorized"),
    Unavailable("SSH server unavailable"),
}

internal class SshTerminalModel(application: Application) : AndroidViewModel(application) {
    private data class Size(val columns: Int, val rows: Int)
    private var identity: Pair<String, Pairing>? = null
    private var updateSession = false
    private var backupSession = false
    private var storageAuthorization: String? = null
    @Volatile private var permitsAccess: () -> Boolean = { false }
    private var job: Job? = null
    @Volatile private var attempt: SshConnectAttempt? = null
    private var input: Channel<ByteArray>? = null
    private var dimensions = MutableStateFlow(Size(80, 24))
    private val mutableStatus = MutableStateFlow(TerminalStatus.Ready)
    val status = mutableStatus.asStateFlow()
    private val mutableBuffer = MutableStateFlow<TerminalBuffer?>(null)
    val buffer = mutableBuffer.asStateFlow()

    fun open(sessionId: String, pairing: Pairing, allowed: () -> Boolean) =
        openSession(sessionId, pairing, allowed, update = false)

    fun openUpdate(sessionId: String, pairing: Pairing, allowed: () -> Boolean) =
        openSession(sessionId, pairing, allowed, update = true)

    fun openBackup(sessionId: String, pairing: Pairing, allowed: () -> Boolean) =
        openSession(sessionId, pairing, allowed, update = false, backup = true)

    fun openStorage(sessionId: String, pairing: Pairing, request: String, allowed: () -> Boolean) =
        openSession(sessionId, pairing, allowed, update = false, storageRequest = request)

    private fun openSession(sessionId: String, pairing: Pairing, allowed: () -> Boolean,
        update: Boolean, backup: Boolean = false, storageRequest: String? = null) {
        if (!allowed() || pairing.ssh == null) return
        if (identity == (sessionId to pairing) && updateSession == update && backupSession == backup &&
            storageAuthorization == storageRequest) return
        clear()
        identity = sessionId to pairing
        updateSession = update
        backupSession = backup
        storageAuthorization = storageRequest
        permitsAccess = allowed
        connect()
    }

    fun connect() {
        val (_, paired) = identity ?: return
        val target = paired.ssh ?: return
        if (!permitsAccess() || job?.isActive == true) return
        mutableBuffer.value?.close()
        val outbound = Channel<ByteArray>(64, onUndeliveredElement = { it.fill(0) })
        val connector = SshConnectAttempt()
        val screen = TerminalBuffer(
            onInput = { bytes ->
                if (permitsAccess() && mutableStatus.value == TerminalStatus.Connected) {
                    // Abort on backpressure. Silently dropping bytes could change a command.
                    val copy = bytes.copyOf()
                    if (outbound.trySend(copy).isFailure) {
                        copy.fill(0)
                        disconnect()
                    }
                }
            },
            onResize = { columns, rows, _, _ -> dimensions.value = Size(columns, rows) },
        )
        input = outbound
        attempt = connector
        mutableBuffer.value = screen
        mutableStatus.value = TerminalStatus.Connecting
        val attachUpdate = updateSession
        val attachBackup = backupSession
        val authorizeStorage = storageAuthorization
        job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val size = dimensions.value
                    val connection = SshTransport(getApplication()).connect(paired, target, size.columns, size.rows,
                        onStage = { stage ->
                            if (attempt === connector) mutableStatus.value = when (stage) {
                                SshStage.VERIFYING_HOST -> TerminalStatus.Verifying
                                SshStage.AUTHENTICATING -> TerminalStatus.Authenticating
                            }
                        }, attempt = connector, updateSession = attachUpdate,
                        backupSession = attachBackup,
                        allowed = { attempt === connector && permitsAccess() },
                        storageAuthorization = authorizeStorage)
                    try {
                        if (!permitsAccess() || attempt !== connector) return@withContext
                        mutableStatus.value = TerminalStatus.Connected
                        coroutineScope {
                            val resize = launch {
                                dimensions.collect { connection.resize(it.columns, it.rows) }
                            }
                            val writer = launch {
                                for (bytes in outbound) {
                                    try {
                                        if (!permitsAccess() || attempt !== connector) break
                                        connection.output.write(bytes)
                                        connection.output.flush()
                                    } finally { bytes.fill(0) }
                                }
                            }
                            val errors = launch { pump(connection.errorInput, screen, connector) }
                            try {
                                pump(connection.input, screen, connector)
                            } finally {
                                connection.close()
                                writer.cancel()
                                resize.cancel()
                                errors.cancel()
                            }
                        }
                    } finally { connection.close() }
                }
                if (attempt === connector) mutableStatus.value = TerminalStatus.Lost
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SshFailure) {
                if (attempt === connector) mutableStatus.value = when (failure.kind) {
                    SshFailure.Kind.NO_VPN -> TerminalStatus.NoVpn
                    SshFailure.Kind.HOST_KEY -> TerminalStatus.HostKey
                    SshFailure.Kind.KEY_MISSING -> TerminalStatus.NoKey
                    SshFailure.Kind.AUTHENTICATION -> TerminalStatus.Unauthorized
                    SshFailure.Kind.CONNECTION -> TerminalStatus.Unavailable
                }
            } catch (_: Exception) {
                if (attempt === connector) mutableStatus.value = if (mutableStatus.value == TerminalStatus.Connected)
                    TerminalStatus.Lost else TerminalStatus.Unavailable
            } finally {
                outbound.cancel()
                connector.close()
            }
        }
    }

    private suspend fun pump(stream: InputStream, screen: TerminalBuffer, connector: SshConnectAttempt) {
        val bytes = ByteArray(16 * 1024)
        try {
            while (true) {
                val count = stream.read(bytes)
                if (count < 0) break
                if (count > 0 && attempt === connector && permitsAccess()) screen.append(bytes, length = count)
            }
        } finally { bytes.fill(0) }
    }

    fun disconnect() {
        val previous = attempt
        attempt = null
        previous?.close()
        input?.cancel()
        input = null
        job?.cancel()
        job = null
        mutableStatus.value = TerminalStatus.Disconnected
    }

    fun clear() {
        disconnect()
        mutableBuffer.value?.close()
        mutableBuffer.value = null
        identity = null
        updateSession = false
        backupSession = false
        storageAuthorization = null
        permitsAccess = { false }
        mutableStatus.value = TerminalStatus.Ready
    }

    fun retainOnly(sessionId: String?) {
        if (identity?.first != sessionId) clear()
    }

    override fun onCleared() = clear()
}
