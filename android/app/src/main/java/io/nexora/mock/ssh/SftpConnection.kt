package io.nexora.mock.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal enum class SftpKind { Directory, File, Link, Other }
internal data class SftpAttributes(
    val kind: SftpKind,
    val size: Long?,
    val modifiedSeconds: Long?,
    val permissions: Int?,
    val uid: Long?,
    val gid: Long?,
)
internal data class SftpEntry(val name: String, val attributes: SftpAttributes)
internal data class SftpFilesystem(val id: Long, val readOnly: Boolean)

internal class SftpFailure(val kind: Kind) : IOException() {
    enum class Kind { SUBSYSTEM, MISSING, DENIED, CONNECTION, UNSUPPORTED, INVALID_PATH, EXISTS, READ_ONLY, TOO_MANY, FAILED }
}

/** Dedicated to Files. Serialize blocking operations off main and close to cancel at any time. */
internal class SftpConnection(
    private val session: Session,
    private val channel: ChannelSftp,
    private val attempt: SshConnectAttempt,
    private val timer: ScheduledExecutorService,
) : Closeable {
    val isConnected get() = session.isConnected && channel.isConnected

    fun home(): String = request { checkedPath(channel.home) }
    fun realpath(path: String): String = request { checkedPath(channel.realpath(checkedPath(path))) }
    fun lstat(path: String): SftpAttributes = request { attributes(channel.lstat(sftpGlobLiteral(path))) }
    fun linkTarget(path: String): String = request { channel.readlink(sftpGlobLiteral(path)) }

    fun read(path: String, offset: Long = 0L, consume: (InputStream) -> Unit) {
        if (offset < 0) throw SftpFailure(SftpFailure.Kind.INVALID_PATH)
        val activity = AtomicLong(System.nanoTime())
        val stalled = timer.scheduleWithFixedDelay({
            if (System.nanoTime() - activity.get() > TimeUnit.SECONDS.toNanos(120)) attempt.close()
        }, 10, 10, TimeUnit.SECONDS)
        try {
            request(timeoutSeconds = 0) {
                channel.get(sftpGlobLiteral(path), null, offset).use { input ->
                    consume(object : FilterInputStream(input) {
                        override fun read(): Int {
                            activity.set(System.nanoTime())
                            return input.read()
                        }
                        override fun read(buffer: ByteArray, start: Int, count: Int): Int {
                            activity.set(System.nanoTime())
                            return input.read(buffer, start, count)
                        }
                    })
                }
            }
        } finally {
            stalled.cancel(false)
        }
    }

    fun statVfs(path: String): SftpFilesystem = request {
        val stats = channel.statVFS(sftpGlobLiteral(path))
        SftpFilesystem(stats.fileSystemID, stats.mountFlag and 1L != 0L)
    }

    fun list(path: String): List<SftpEntry> = request {
        val entries = ArrayList<SftpEntry>()
        val names = HashSet<String>()
        var limitReached = false
        val literal = sftpGlobLiteral(path)
        if (!channel.lstat(literal).isDir) throw SftpFailure(SftpFailure.Kind.INVALID_PATH)
        // Pass a literal directory. JSch's glob-selection rules would hide dotfiles.
        channel.ls(literal) { entry ->
            val name = entry.filename
            if (entries.size >= MAX_ENTRIES) {
                limitReached = true
                ChannelSftp.LsEntrySelector.BREAK
            } else {
                if (validEntryName(name) && names.add(name)) entries.add(SftpEntry(name, attributes(entry.attrs)))
                ChannelSftp.LsEntrySelector.CONTINUE
            }
        }
        if (limitReached) throw SftpFailure(SftpFailure.Kind.TOO_MANY)
        entries
    }

    fun mkdir(path: String) {
        val safe = checkedPath(path)
        if (safe == "/") throw SftpFailure(SftpFailure.Kind.INVALID_PATH)
        // mkdir itself cannot replace an existing entry. lstat improves the error
        // message for OpenSSH's generic SSH_FX_FAILURE without authorizing a write.
        try {
            request { channel.mkdir(safe) }
        } catch (failure: SftpFailure) {
            if (failure.kind != SftpFailure.Kind.FAILED) throw failure
            try {
                lstat(safe)
            } catch (check: SftpFailure) {
                if (check.kind == SftpFailure.Kind.MISSING || check.kind == SftpFailure.Kind.DENIED) throw failure
                throw check
            }
            throw SftpFailure(SftpFailure.Kind.EXISTS)
        }
    }

    /** One fixed, unprivileged helper on the already pinned SSH session. Never interpolates shell text. */
    fun filesRequest(header: ByteArray, timeoutSeconds: Long, body: ((OutputStream) -> Unit)? = null): String =
        request(timeoutSeconds = timeoutSeconds) {
            require(header.size in 1..16_384)
            val exec = session.openChannel("exec") as ChannelExec
            try {
                exec.setCommand("/usr/local/bin/nexora-files request")
                exec.setErrStream(object : OutputStream() { override fun write(value: Int) = Unit })
                val response = exec.inputStream
                val output = exec.outputStream
                exec.connect(7_000)
                var writeError: IOException? = null
                try {
                    output.use {
                        it.write(header)
                        it.write('\n'.code)
                        body?.invoke(it)
                    }
                } catch (failure: IOException) {
                    writeError = failure
                }
                val result = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = response.read(buffer)
                    if (count < 0) break
                    if (result.size() + count > 512 * 1024) throw SftpFailure(SftpFailure.Kind.TOO_MANY)
                    result.write(buffer, 0, count)
                }
                if (result.size() == 0) {
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                    while (!exec.isClosed && exec.exitStatus == -1 && System.nanoTime() < until) Thread.sleep(15)
                    if (exec.exitStatus == 127) throw SftpFailure(SftpFailure.Kind.UNSUPPORTED)
                    throw writeError ?: SftpFailure(SftpFailure.Kind.FAILED)
                }
                result.toString(Charsets.UTF_8.name())
            } catch (failure: com.jcraft.jsch.JSchException) {
                throw SftpFailure(if (isConnected) SftpFailure.Kind.FAILED else SftpFailure.Kind.CONNECTION)
            } finally {
                exec.disconnect()
            }
        }

    // OpenSSH's SFTP v3 rename can overwrite a concurrently created directory.
    // JSch's POSIX rename extension also replaces destination entries by design.
    val canRename: Boolean get() = false

    private inline fun <T> request(timeoutSeconds: Long = 15, block: () -> T): T {
        if (!isConnected) throw SftpFailure(SftpFailure.Kind.CONNECTION)
        val deadline = timeoutSeconds.takeIf { it > 0 }?.let { timer.schedule({ attempt.close() }, it, TimeUnit.SECONDS) }
        try {
            return block()
        } catch (failure: SftpException) {
            throw SftpFailure(when {
                !isConnected -> SftpFailure.Kind.CONNECTION
                failure.id == ChannelSftp.SSH_FX_NO_SUCH_FILE -> SftpFailure.Kind.MISSING
                failure.id == ChannelSftp.SSH_FX_PERMISSION_DENIED -> SftpFailure.Kind.DENIED
                failure.id == ChannelSftp.SSH_FX_CONNECTION_LOST || failure.id == ChannelSftp.SSH_FX_NO_CONNECTION ->
                    SftpFailure.Kind.CONNECTION
                failure.id == ChannelSftp.SSH_FX_OP_UNSUPPORTED -> SftpFailure.Kind.UNSUPPORTED
                failure.message.equals("Read-only file system", ignoreCase = true) -> SftpFailure.Kind.READ_ONLY
                else -> SftpFailure.Kind.FAILED
            })
        } catch (failure: IOException) {
            if (failure !is SftpFailure && !isConnected) throw SftpFailure(SftpFailure.Kind.CONNECTION)
            throw failure
        } finally {
            deadline?.cancel(false)
        }
    }

    override fun close() {
        attempt.close()
        channel.disconnect()
        session.disconnect()
    }

    private fun attributes(raw: SftpATTRS): SftpAttributes {
        val flags = raw.flags
        val kind = when {
            raw.isDir -> SftpKind.Directory
            raw.isReg -> SftpKind.File
            raw.isLink -> SftpKind.Link
            else -> SftpKind.Other
        }
        return SftpAttributes(
            kind,
            raw.size.takeIf { flags and 1 != 0 && it >= 0 },
            raw.mTime.toLong().and(0xffffffffL).takeIf { flags and 8 != 0 },
            raw.permissions.takeIf { flags and 4 != 0 },
            raw.uId.toLong().and(0xffffffffL).takeIf { flags and 2 != 0 },
            raw.gId.toLong().and(0xffffffffL).takeIf { flags and 2 != 0 },
        )
    }

    private companion object {
        const val MAX_ENTRIES = 10_000
    }
}

private fun validEntryName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && name.length <= 255 &&
        name.none { it == '/' || it == '\uFFFD' || it.isISOControl() }

private fun checkedPath(path: String): String {
    if (path.length > 4096 || !path.startsWith('/') ||
        (path != "/" && path.substring(1).split('/').any { !validEntryName(it) })
    ) throw SftpFailure(SftpFailure.Kind.INVALID_PATH)
    return path
}

/** JSch lstat, ls and statVFS glob. REALPATH and MKDIR consume a literal path. */
internal fun sftpGlobLiteral(path: String) = buildString {
    for (character in checkedPath(path)) {
        if (character == '\\' || character == '*' || character == '?') append('\\')
        append(character)
    }
}
