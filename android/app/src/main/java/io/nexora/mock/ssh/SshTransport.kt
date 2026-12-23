package io.nexora.mock.ssh

import android.content.Context
import android.net.ConnectivityManager
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchAlgoNegoFailException
import com.jcraft.jsch.Logger
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import io.nexora.mock.auth.Pairing
import io.nexora.mock.auth.SshTarget
import io.nexora.mock.auth.overlayNetwork
import io.nexora.mock.backup.BackgroundSudoPrompt
import io.nexora.mock.backup.sendBackupPassword
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

internal enum class SshStage { VERIFYING_HOST, AUTHENTICATING }

internal enum class SshUpdateCommand(val command: String) {
    Status("/usr/local/libexec/nexora-system-update status"),
    Start("/usr/local/libexec/nexora-system-update start"),
    StartWithRestorePoint("/usr/local/libexec/nexora-system-update start-with-restore-point"),
    Attach("/usr/local/libexec/nexora-system-update attach"),
}

internal enum class SshBackupCommand(val command: String) {
    Status("/usr/local/libexec/nexora-system-backup status"),
    Start("/usr/local/libexec/nexora-system-backup start"),
    Attach("/usr/local/libexec/nexora-system-backup attach"),
}

internal class SshFailure(val kind: Kind) : IOException() {
    enum class Kind { NO_VPN, HOST_KEY, KEY_MISSING, AUTHENTICATION, CONNECTION }
}

internal class SshUpdateUnavailable(val missing: Boolean) : IOException()
internal class SshDiscoverUnavailable(val missing: Boolean) : IOException()

internal class SshBackupAuthorizationFailure(val kind: Kind, val passwordRejected: Boolean = false) : IOException() {
    enum class Kind { CANCELLED, REJECTED, UNAVAILABLE, UNCONFIRMED }
}

/**
 * Cancel from another thread, including while the SSH library is blocked on a socket.
 * An attempt belongs to exactly one connection and must never be reused.
 */
internal class SshConnectAttempt : Closeable {
    private val lock = Any()
    private var stopped = false
    private var socket: Socket? = null

    fun attach(opened: Socket) = synchronized(lock) {
        if (stopped) {
            closeQuietly(opened)
            throw IOException("SSH connection canceled")
        }
        check(socket == null)
        socket = opened
    }

    override fun close() {
        val opened = synchronized(lock) {
            stopped = true
            socket.also { socket = null }
        }
        closeQuietly(opened)
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
            // The socket is already closed or unusable.
        }
    }
}

internal class SshConnection(
    private val session: Session,
    private val channel: Channel,
    private val attempt: SshConnectAttempt,
    val input: InputStream,
    val errorInput: InputStream,
    val output: OutputStream,
    private val resizePty: (Int, Int, Int, Int) -> Unit,
) : Closeable {
    fun resize(columns: Int, rows: Int) {
        resizePty(columns.coerceIn(2, 500), rows.coerceIn(2, 500), 0, 0)
    }

    override fun close() {
        attempt.close()
        channel.disconnect()
        session.disconnect()
    }
}

/** Blocking API. Call connect, resize, stream operations and close off the UI thread. */
internal class SshTransport(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val keys = SshKeyStore(context)

    fun connect(
        pairing: Pairing,
        target: SshTarget,
        columns: Int,
        rows: Int,
        onStage: (SshStage) -> Unit,
        attempt: SshConnectAttempt = SshConnectAttempt(),
        updateSession: Boolean = false,
        backupSession: Boolean = false,
        allowed: () -> Boolean = { true },
        storageAuthorization: String? = null,
    ): SshConnection = withSession(pairing, target, onStage, attempt) { session ->
        val width = columns.coerceIn(2, 500)
        val height = rows.coerceIn(2, 500)
        val channel: Channel
        val resize: (Int, Int, Int, Int) -> Unit
        if (updateSession || backupSession || storageAuthorization != null) {
            check(allowed())
            val exec = session.openChannel("exec") as ChannelExec
            exec.setCommand(when {
                storageAuthorization != null -> storageAuthorizationCommand(storageAuthorization)
                backupSession -> SshBackupCommand.Attach.command
                else -> SshUpdateCommand.Attach.command
            })
            exec.setPty(true)
            exec.setPtyType("xterm-256color", width, height, 0, 0)
            channel = exec
            resize = exec::setPtySize
        } else {
            val shell = session.openChannel("shell") as ChannelShell
            shell.setPtyType("xterm-256color", width, height, 0, 0)
            channel = shell
            resize = shell::setPtySize
        }
        val input = channel.inputStream
        val errorInput = channel.extInputStream
        val output = channel.outputStream
        channel.connect(CONNECT_TIMEOUT_MS)
        SshConnection(session, channel, attempt, input, errorInput, output, resize)
    }

    fun updateRequest(
        pairing: Pairing,
        command: SshUpdateCommand,
        attempt: SshConnectAttempt,
        allowed: () -> Boolean,
    ): String {
        require(command != SshUpdateCommand.Attach)
        return fixedRequest(pairing, command.command, attempt, null, allowed)
    }

    fun backgroundUpdateStatus(
        pairing: Pairing, id: String?, attempt: SshConnectAttempt, allowed: () -> Boolean,
    ): String {
        require(id == null || backupOperationId.matches(id))
        return fixedRequest(pairing, "/usr/local/libexec/nexora-system-update background-status" +
            id?.let { " $it" }.orEmpty(), attempt, null, allowed)
    }

    fun certificatesStatus(
        pairing: Pairing, id: String?, attempt: SshConnectAttempt, allowed: () -> Boolean,
    ): String {
        require(id == null || backupOperationId.matches(id))
        val idArgument = id?.let { " $it" }.orEmpty()
        return fixedRequest(pairing, "$certificateHelper status$idArgument", attempt, null, allowed)
    }

    fun certificatesSubmit(
        pairing: Pairing, id: String, action: String, endpoint: String?, attempt: SshConnectAttempt,
        allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String {
        require(backupOperationId.matches(id))
        require(action in setOf("enable", "renew", "remove", "rotate"))
        require(if (action == "rotate") endpoint == null else endpoint != null && backupOperationId.matches(endpoint))
        val endpointArgument = endpoint?.let { " $it" }.orEmpty()
        return sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
            "/usr/bin/sudo -k -S -p '$prompt' -- $certificateHelper submit $id $action$endpointArgument"
        }
    }

    fun backgroundUpdateAuthorize(
        pairing: Pairing, id: String, restorePoint: Boolean, response: Pair<String, String>?,
        attempt: SshConnectAttempt, allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String {
        require(backupOperationId.matches(id))
        val request = if (response == null) {
            "background-submit $id " + if (restorePoint) "snapshot" else "plain"
        } else {
            require(backupOperationId.matches(response.first) && response.second.length <= 120)
            require(response.second.all { it in ' ' .. '~' })
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
                response.second.ifEmpty { " " }.toByteArray(Charsets.US_ASCII),
            )
            "background-respond $id ${response.first} $encoded"
        }
        return sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
            "/usr/bin/sudo -k -S -p '$prompt' -- /usr/local/libexec/nexora-system-update $request"
        }
    }

    fun backupRequest(
        pairing: Pairing,
        command: SshBackupCommand,
        attempt: SshConnectAttempt,
        payload: ByteArray?,
        allowed: () -> Boolean,
    ): String {
        require(command != SshBackupCommand.Attach)
        require(if (command == SshBackupCommand.Start) payload != null && payload.size in 1..8192 else payload == null)
        return fixedRequest(pairing, command.command, attempt, payload, allowed)
    }

    fun driveProtectionControl(
        pairing: Pairing, action: String, incident: String?, attempt: SshConnectAttempt,
        allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String = sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
        driveProtectionAuthorizationCommand(action, incident, prompt)
    }

    fun storageProvisionReport(pairing: Pairing, attempt: SshConnectAttempt, allowed: () -> Boolean): String =
        fixedRequest(pairing, "/usr/bin/cat /run/nexora-storage-provision/status.json", attempt, null, allowed)

    fun storageProvisionSubmit(
        pairing: Pairing, request: String, attempt: SshConnectAttempt,
        allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String = sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
        storageBackgroundAuthorizationCommand(request, prompt)
    }

    fun filesAdminCapabilities(pairing: Pairing, attempt: SshConnectAttempt, allowed: () -> Boolean): String =
        fixedRequest(pairing, "$filesAdminHelper capabilities", attempt, null, allowed)

    fun filesAdminStatus(pairing: Pairing, id: String, attempt: SshConnectAttempt, allowed: () -> Boolean): String =
        fixedRequest(pairing, filesAdminStatusCommand(id), attempt, null, allowed)

    fun filesAdminSubmit(
        pairing: Pairing, payload: ByteArray, attempt: SshConnectAttempt,
        allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String = sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
        filesAdminSubmitCommand(payload, prompt)
    }

    fun backgroundBackupStatus(
        pairing: Pairing, operationId: String?, attempt: SshConnectAttempt, allowed: () -> Boolean,
    ): String {
        require(operationId == null || backupOperationId.matches(operationId))
        val argument = operationId?.let { " $it" }.orEmpty()
        return fixedRequest(pairing, "$backupHelper background-status$argument", attempt, null, allowed)
    }

    fun backgroundBackupSubmit(
        pairing: Pairing, operationId: String, payload: ByteArray, attempt: SshConnectAttempt,
        allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String {
        require(backupOperationId.matches(operationId) && payload.size in 1..8192)
        val argument = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        return sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
            "/usr/bin/sudo -k -S -p '$prompt' -- $backupHelper background-submit $operationId $argument"
        }
    }

    private fun sudoAuthorization(
        pairing: Pairing, attempt: SshConnectAttempt, allowed: () -> Boolean, onPassword: () -> CharArray?,
        buildCommand: (String) -> String,
    ): String {
        check(allowed())
        val token = UUID.randomUUID().toString().replace("-", "")
        val prompt = "[NEXORA_SUDO_$token]"
        val command = buildCommand(prompt)
        return withSession(pairing, checkNotNull(pairing.ssh), {}, attempt, separateChannelDeadline = true) { session ->
            val channel = session.openChannel("exec") as ChannelExec
            val deadline = timer.schedule({ attempt.close() }, 105, TimeUnit.SECONDS)
            try {
                channel.setCommand(command)
                channel.setPty(false)
                val input = channel.inputStream
                val errors = channel.extInputStream
                val output = channel.outputStream
                if (!allowed()) throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.CANCELLED)
                channel.connect(CONNECT_TIMEOUT_MS)
                readBackupAuthorization(channel, input, errors, output, prompt, allowed, onPassword)
            } finally {
                deadline.cancel(false)
                attempt.close()
                channel.disconnect()
                session.disconnect()
            }
        }
    }

    private fun readBackupAuthorization(
        channel: ChannelExec, input: InputStream, errors: InputStream, output: OutputStream,
        prompt: String, allowed: () -> Boolean, onPassword: () -> CharArray?,
    ): String {
        val challenge = BackgroundSudoPrompt(prompt)
        val rejection = SudoPasswordRejection(prompt)
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var sent = false
        var stderrCount = 0
        while (true) {
            if (!allowed()) throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.CANCELLED)
            var activity = false
            val count = input.available().coerceAtMost(buffer.size)
            if (count > 0) {
                val received = input.read(buffer, 0, count)
                if (received > 0) {
                    if (body.size() + received > 64 * 1024) {
                        throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.UNCONFIRMED)
                    }
                    body.write(buffer, 0, received)
                    activity = true
                }
            }
            while (errors.available() > 0) {
                val byte = errors.read()
                if (byte < 0) break
                activity = true
                if (++stderrCount > 8192) {
                    throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.UNCONFIRMED)
                }
                rejection.feed(byte)
                if (!challenge.feed(byte) || body.size() != 0) continue
                if (sent) throw SshBackupAuthorizationFailure(SshBackupAuthorizationFailure.Kind.REJECTED, passwordRejected = true)
                val password = onPassword() ?: throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.CANCELLED)
                try {
                    if (!allowed()) throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.CANCELLED)
                    if (channel.isClosed) throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.UNCONFIRMED)
                    if (!output.sendBackupPassword(password)) throw backupAuthFailure(SshBackupAuthorizationFailure.Kind.REJECTED)
                    sent = true
                    output.close() // Send EOF after the only authorized answer. Do not close the channel.
                } finally {
                    password.fill('\u0000')
                }
            }
            if (channel.isClosed && input.available() == 0 && errors.available() == 0) {
                if (body.size() > 0) return body.toString(Charsets.UTF_8.name())
                if (sent && channel.exitStatus == 1 && rejection.confirmed) {
                    throw SshBackupAuthorizationFailure(SshBackupAuthorizationFailure.Kind.REJECTED, passwordRejected = true)
                }
                throw backupAuthFailure(when (channel.exitStatus) {
                    -1 -> SshBackupAuthorizationFailure.Kind.UNCONFIRMED
                    126, 127 -> SshBackupAuthorizationFailure.Kind.UNAVAILABLE
                    1 -> if (sent) SshBackupAuthorizationFailure.Kind.REJECTED else SshBackupAuthorizationFailure.Kind.UNAVAILABLE
                    else -> SshBackupAuthorizationFailure.Kind.UNCONFIRMED
                })
            }
            if (!activity) Thread.sleep(20)
        }
    }

    private fun fixedRequest(
        pairing: Pairing, command: String, attempt: SshConnectAttempt, payload: ByteArray?, allowed: () -> Boolean,
    ): String {
        check(allowed())
        val target = checkNotNull(pairing.ssh)
        return withSession(pairing, target, {}, attempt) { session ->
            val channel = session.openChannel("exec") as ChannelExec
            val deadline = timer.schedule({ attempt.close() }, 25, TimeUnit.SECONDS)
            try {
                channel.setCommand(command)
                if (payload != null) channel.setInputStream(ByteArrayInputStream(payload))
                channel.setErrStream(object : OutputStream() { override fun write(value: Int) = Unit })
                check(allowed())
                val input = channel.inputStream
                channel.connect(CONNECT_TIMEOUT_MS)
                val body = ByteArrayOutputStream()
                val bytes = ByteArray(8192)
                while (true) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    check(allowed() && body.size() + count <= 512 * 1024)
                    body.write(bytes, 0, count)
                }
                if (body.size() == 0) throw SshUpdateUnavailable(missing = channel.exitStatus == 127)
                body.toString(Charsets.UTF_8.name())
            } finally {
                deadline.cancel(false)
                channel.disconnect()
                session.disconnect()
            }
        }
    }

    fun discoverStorageAuthorize(
        pairing: Pairing, drive: String, attempt: SshConnectAttempt, allowed: () -> Boolean,
        onPassword: () -> CharArray?,
    ): String = sudoAuthorization(pairing, attempt, allowed, onPassword) { prompt ->
        discoverStorageAuthorizationCommand(drive, prompt)
    }

    fun discoverRequest(
        pairing: Pairing,
        request: ByteArray,
        attempt: SshConnectAttempt,
        allowed: () -> Boolean,
    ): String {
        require(request.size in 1..8192)
        check(allowed())
        val target = checkNotNull(pairing.ssh)
        return withSession(pairing, target, {}, attempt) { session ->
            val channel = session.openChannel("exec") as ChannelExec
            val deadline = timer.schedule({ attempt.close() }, 22, TimeUnit.SECONDS)
            try {
                channel.setCommand("/usr/local/bin/nexora-apps request")
                channel.setErrStream(object : OutputStream() { override fun write(value: Int) = Unit })
                val input = channel.inputStream
                val output = channel.outputStream
                check(allowed())
                channel.connect(CONNECT_TIMEOUT_MS)
                check(allowed())
                output.use { it.write(request) }
                val body = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (!allowed() || body.size() + count > 256 * 1024) throw SshDiscoverUnavailable(false)
                    body.write(buffer, 0, count)
                }
                if (body.size() == 0) throw SshDiscoverUnavailable(missing = channel.exitStatus == 127)
                check(allowed())
                body.toString(Charsets.UTF_8.name())
            } finally {
                deadline.cancel(false)
                attempt.close()
                channel.disconnect()
                session.disconnect()
            }
        }
    }

    fun openSftp(
        pairing: Pairing,
        target: SshTarget,
        onStage: (SshStage) -> Unit = {},
        attempt: SshConnectAttempt = SshConnectAttempt(),
    ): SftpConnection = withSession(pairing, target, onStage, attempt) { session ->
        val channel = session.openChannel("sftp") as ChannelSftp
        try {
            channel.connect(CONNECT_TIMEOUT_MS)
        } catch (_: Exception) {
            if (!session.isConnected || manager.overlayNetwork(pairing) == null) {
                throw SshFailure(SshFailure.Kind.CONNECTION)
            }
            throw SftpFailure(SftpFailure.Kind.SUBSYSTEM)
        }
        SftpConnection(session, channel, attempt, timer)
    }

    private fun <T> withSession(
        pairing: Pairing,
        target: SshTarget,
        onStage: (SshStage) -> Unit,
        attempt: SshConnectAttempt,
        separateChannelDeadline: Boolean = false,
        open: (Session) -> T,
    ): T {
        require(pairing.ssh == target)
        require(target.hostKeyAlgorithm == SSH_ED25519)
        val network = manager.overlayNetwork(pairing) ?: throw SshFailure(SshFailure.Kind.NO_VPN)
        val pin = HostPin(target.hostKeyFingerprint, onStage)
        val jsch = JSch().apply { setInstanceLogger(silentLogger) }
        val session = jsch.getSession(target.username, pairing.ip, target.port).apply {
            setDaemonThread(true)
            setHostKeyRepository(pin)
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("server_host_key", SSH_ED25519)
            setConfig("PreferredAuthentications", "publickey")
            setConfig("PubkeyAcceptedAlgorithms", SSH_ED25519)
            setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
            setConfig("xdh", "com.jcraft.jsch.bc.XDH")
            setServerAliveInterval(15_000)
            setServerAliveCountMax(2)
            setSocketFactory(object : SocketFactory {
                override fun createSocket(host: String, port: Int): Socket {
                    check(host == pairing.ip && port == target.port)
                    if (manager.overlayNetwork(pairing) != network) throw SshFailure(SshFailure.Kind.NO_VPN)
                    val address = InetAddress.getByAddress(host.split('.').map { it.toInt().toByte() }.toByteArray())
                    return network.socketFactory.createSocket().also { socket ->
                        attempt.attach(socket)
                        socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                    }
                }

                override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
                override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
            })
        }
        var opened = false
        val deadline = timer.schedule({ attempt.close() }, 20, TimeUnit.SECONDS)
        try {
            val authenticated = keys.withSeed { seed ->
                val identity = DeviceIdentity(seed)
                jsch.addIdentity(identity, null)
                try {
                    onStage(SshStage.VERIFYING_HOST)
                    session.connect(CONNECT_TIMEOUT_MS)
                    // SSH uses an initial "none" probe. Refuse a server that accepts it.
                    if (!identity.signed) throw SshFailure(SshFailure.Kind.AUTHENTICATION)
                } finally {
                    jsch.removeIdentity(identity)
                }
                true
            }
            if (authenticated != true) throw SshFailure(SshFailure.Kind.KEY_MISSING)
            if (separateChannelDeadline) deadline.cancel(false)
            return open(session).also { opened = true }
        } catch (failure: Exception) {
            if (failure is SshFailure || failure is SftpFailure || failure is SshUpdateUnavailable ||
                failure is SshBackupAuthorizationFailure || failure is SshDiscoverUnavailable) throw failure
            throw SshFailure(when {
                manager.overlayNetwork(pairing) != network -> SshFailure.Kind.NO_VPN
                pin.rejected || (failure as? JSchAlgoNegoFailException)?.algorithmName == "server_host_key" ->
                    SshFailure.Kind.HOST_KEY
                failure.message?.startsWith("Auth fail") == true -> SshFailure.Kind.AUTHENTICATION
                else -> SshFailure.Kind.CONNECTION
            })
        } finally {
            deadline.cancel(false)
            if (!opened) {
                attempt.close()
                session.disconnect()
            }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 7_000
        const val backupHelper = "/usr/local/libexec/nexora-system-backup"
        const val certificateHelper = "/usr/local/libexec/nexora-certificates/nexora-certificates"
        val backupOperationId = Regex("[0-9a-f]{32}")
        fun backupAuthFailure(kind: SshBackupAuthorizationFailure.Kind) = SshBackupAuthorizationFailure(kind)
        val timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Nexora SSH deadline").apply { isDaemon = true }
        }
        val silentLogger = object : Logger {
            override fun isEnabled(level: Int) = false
            override fun log(level: Int, message: String) = Unit
        }
    }
}

private const val filesAdminHelper = "/usr/local/bin/nexora-files-admin"
private val filesRequestId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal fun filesAdminStatusCommand(id: String): String {
    require(filesRequestId.matches(id))
    return "$filesAdminHelper status $id"
}

/** Accept only sudo's explicit password errors. Stderr is bounded and never shown or logged. */
internal class SudoPasswordRejection(private val prompt: String) {
    private val line = StringBuilder()
    private var overflow = false
    var confirmed = false
        private set

    fun feed(byte: Int) {
        if (confirmed) return
        if (byte == '\n'.code) {
            if (!overflow) {
                val message = line.toString().trimEnd('\r').removePrefix(prompt)
                confirmed = message == "Sorry, try again." || incorrectAttempt.matches(message)
            }
            line.clear()
            overflow = false
        } else if (line.length < 160) {
            line.append(byte.toChar())
        } else {
            overflow = true
        }
    }

    private companion object {
        val incorrectAttempt = Regex("sudo: [1-9][0-9]* incorrect password attempts?")
    }
}

internal fun filesAdminSubmitCommand(payload: ByteArray, prompt: String): String {
    require(payload.size in 1..16_384 && prompt.matches(Regex("\\[NEXORA_SUDO_[0-9a-f]{32}\\]")))
    val argument = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    return "/usr/bin/env LC_ALL=C /usr/bin/sudo -k -S -p '$prompt' -- $filesAdminHelper submit $argument"
}

internal fun storageAuthorizationCommand(request: String): String {
    require(request.matches(Regex("[A-Za-z0-9_-]{1,8192}")))
    return "/usr/bin/sudo -k -- /usr/bin/python3 -I -B /usr/local/libexec/nexora-storage-provision/engine.py submit $request"
}

internal fun storageBackgroundAuthorizationCommand(request: String, prompt: String): String {
    require(request.matches(Regex("[A-Za-z0-9_-]{1,8192}")))
    require(prompt.matches(Regex("\\[NEXORA_SUDO_[0-9a-f]{32}\\]")))
    return "/usr/bin/sudo -k -S -p '$prompt' -- /usr/bin/python3 -I -B /usr/local/libexec/nexora-storage-provision/engine.py submit-background $request"
}

internal fun driveProtectionAuthorizationCommand(action: String, incident: String?, prompt: String): String {
    require(Regex("""\[NEXORA_SUDO_[0-9a-f]{32}\]""").matches(prompt))
    require(when (action) {
        "enable", "disable" -> incident == null
        "acknowledge", "restore" -> incident != null && Regex("[a-f0-9]{16,64}").matches(incident)
        else -> false
    })
    val target = incident?.let { " $it" }.orEmpty()
    return "/usr/bin/sudo -k -S -p '$prompt' -- /usr/bin/python3 -I -B " +
        "/usr/local/libexec/nexora-drive-protection/drive-protection.py control $action$target"
}

internal class DeviceIdentity(private val seed: ByteArray) : Identity {
    var signed = false
        private set

    override fun getPublicKeyBlob(): ByteArray = ed25519PublicBlob(seed)
    override fun getSignature(data: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, Ed25519PrivateKeyParameters(seed, 0))
        update(data, 0, data.size)
        sshEd25519Blob(generateSignature()).also { signed = true }
    }
    override fun getSignature(data: ByteArray, alg: String): ByteArray {
        require(alg == SSH_ED25519)
        return getSignature(data)
    }
    override fun setPassphrase(passphrase: ByteArray?) = passphrase == null
    override fun getName() = "nexora-android"
    override fun getAlgName() = SSH_ED25519
    override fun isEncrypted() = false
    override fun clear() { seed.fill(0) }
}

internal class HostPin(fingerprint: String, private val onStage: (SshStage) -> Unit) : HostKeyRepository {
    private val pin = Base64.getDecoder().decode(fingerprint.removePrefix("SHA256:")).also { require(it.size == 32) }
    var rejected = false
        private set
    private var verified = false

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val publicKeyBytes = Ed25519PrivateKeyParameters.KEY_SIZE
        val accepted = key.size >= publicKeyBytes &&
            key.contentEquals(sshEd25519Blob(key.copyOfRange(key.size - publicKeyBytes, key.size))) &&
            MessageDigest.isEqual(pin, digest)
        if (!accepted) {
            rejected = true
            return HostKeyRepository.CHANGED
        }
        if (!verified) {
            verified = true
            onStage(SshStage.AUTHENTICATING)
        }
        return HostKeyRepository.OK
    }

    override fun add(hostkey: HostKey, userinfo: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID() = "Nexora pairing"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

internal fun discoverStorageAuthorizationCommand(drive: String, prompt: String): String {
    require(Regex("[a-f0-9]{64}").matches(drive))
    require(Regex("""\[NEXORA_SUDO_[a-f0-9]{32}\]""").matches(prompt))
    return "/usr/bin/sudo -k -S -p '$prompt' -- /usr/local/libexec/nexora-app-storage $drive"
}
