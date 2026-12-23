package io.nexora.mock.ssh

import android.content.Context
import io.nexora.mock.auth.Pairing
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class DiscoverSsh(context: Context) {
    private val transport = SshTransport(context.applicationContext)

    suspend fun prepareStorage(
        pairing: Pairing, drive: String, allowed: () -> Boolean, onPassword: suspend () -> CharArray?,
    ) = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine<Unit> { continuation ->
            val attempt = SshConnectAttempt()
            continuation.invokeOnCancellation { attempt.close() }
            try {
                val response = JSONObject(transport.discoverStorageAuthorize(pairing, drive, attempt, allowed) {
                    runBlocking(continuation.context[Job] ?: EmptyCoroutineContext) {
                        withTimeoutOrNull(95_000) { onPassword() }
                    }
                })
                if (!allowed()) throw IOException("Reconnect before continuing the installation.")
                if (!response.optBoolean("ok")) {
                    throw IOException(response.optString("message").take(300)
                        .ifBlank { "Could not prepare the selected storage. Check the server and retry." })
                }
                continuation.resume(Unit)
            } catch (failure: Exception) {
                val message = when (failure) {
                    is SshBackupAuthorizationFailure -> when (failure.kind) {
                        SshBackupAuthorizationFailure.Kind.CANCELLED -> "Storage authorization was cancelled."
                        SshBackupAuthorizationFailure.Kind.REJECTED -> "The server rejected the sudo password or access."
                        SshBackupAuthorizationFailure.Kind.UNAVAILABLE ->
                            "Run Nexora Update or Repair on the server to enable storage authorization."
                        SshBackupAuthorizationFailure.Kind.UNCONFIRMED ->
                            "Storage authorization could not be confirmed. Recheck this drive before retrying."
                    }
                    is IOException -> failure.message ?: "The storage authorization service could not be reached."
                    else -> "The server returned an invalid storage authorization response."
                }
                continuation.resumeWithException(IOException(message))
            } finally {
                attempt.close()
            }
        }
    }

    suspend fun request(pairing: Pairing, request: JSONObject, allowed: () -> Boolean): JSONObject =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                val attempt = SshConnectAttempt()
                continuation.invokeOnCancellation { attempt.close() }
                try {
                    val user = pairing.ssh?.username ?: throw IOException("Configure the Nexora SSH key first.")
                    if (user == "root") throw IOException("Discover requires a rootless Linux account.")
                    if (!allowed()) throw IOException("Connect and sign in before using Discover.")
                    val payload = (request.toString() + "\n").toByteArray(Charsets.UTF_8)
                    val result = transport.discoverRequest(pairing, payload, attempt, allowed)
                    if (!allowed()) throw IOException("Your administrator session changed. Reconnect to continue.")
                    continuation.resume(JSONObject(result))
                } catch (failure: Exception) {
                    val detail = when (failure) {
                        is SshDiscoverUnavailable -> if (failure.missing)
                            "The Discover helper is missing. Run Nexora Update or Repair on the server." else "The deployment worker returned no status."
                        is SshFailure -> when (failure.kind) {
                            SshFailure.Kind.HOST_KEY -> "The SSH host key could not be verified."
                            SshFailure.Kind.KEY_MISSING -> "The device SSH key is missing."
                            SshFailure.Kind.AUTHENTICATION -> "The server rejected this device’s SSH key."
                            else -> "The deployment worker could not be reached over NetBird."
                        }
                        is IOException -> failure.message ?: "The deployment worker is unavailable."
                        else -> "The deployment worker returned an invalid response."
                    }
                    continuation.resumeWithException(IOException(detail))
                } finally {
                    attempt.close()
                }
            }
        }
}
