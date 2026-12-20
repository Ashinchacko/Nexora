package io.nexora.mock

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import io.nexora.mock.ssh.SshConnectAttempt
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.resume

/** Close the actual SSH socket even if the IO thread is blocked in JSch. */
internal suspend fun processExchange(block: (SshConnectAttempt) -> String): String = coroutineScope {
    suspendCancellableCoroutine { reply ->
        val attempt = SshConnectAttempt()
        reply.invokeOnCancellation { attempt.close() }
        launch(Dispatchers.IO) {
            try {
                reply.resume(attempt.use(block))
            } catch (failure: Exception) {
                reply.resumeWithException(failure)
            }
        }
    }
}

/** The verified connection belongs to this request. Never write to the user's PTY. */
internal fun runProcessHelper(session: Session, payload: ByteArray, allowed: () -> Boolean): String {
    require(payload.size in 1..2048)
    try {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand("/usr/local/bin/nexora-process")
        channel.setErrStream(object : OutputStream() { override fun write(value: Int) = Unit })
        val input = channel.inputStream
        val output = channel.outputStream
        check(allowed())
        channel.connect(7000)
        output.use {
            check(allowed())
            it.write(payload)
        }
        val body = ByteArrayOutputStream()
        val chunk = ByteArray(256)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            check(body.size() + count <= 512)
            body.write(chunk, 0, count)
        }
        if (body.size() == 0) return "unavailable"
        return JSONObject(body.toString("UTF-8")).getString("result")
    } finally {
        session.disconnect()
    }
}
