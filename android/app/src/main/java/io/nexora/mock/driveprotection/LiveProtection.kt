package io.nexora.mock.driveprotection

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.Pairing
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.notifications.data.ServerEvent
import io.nexora.mock.notifications.data.ServerEventSource
import io.nexora.mock.notifications.data.ServerEventType
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshTransport
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class LiveProtection(
    val report: ProtectionReport?, val issue: String?, val busy: Boolean, val canAuthorize: Boolean,
    val refreshing: Boolean, val refresh: () -> Unit, val control: (ProtectionAction, String?) -> Unit,
)

private data class ProtectionRequest(val action: ProtectionAction, val id: String?)

@Composable
internal fun DriveProtectionConnection(
    pairing: Pairing, session: String, profileId: String?, server: String,
    notifications: PersistentNotificationsRepository, allowed: () -> Boolean,
    visible: Boolean,
): LiveProtection {
    val context = LocalContext.current.applicationContext
    val auth = remember(context) { PairedAuthRepository.forContext(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val access by rememberUpdatedState(allowed)
    var report by remember(pairing, session) { mutableStateOf<ProtectionReport?>(null) }
    var issue by remember(pairing, session) { mutableStateOf<String?>(null) }
    var controlIssue by remember(pairing, session) { mutableStateOf<String?>(null) }
    var refresh by remember(pairing, session) { mutableIntStateOf(0) }
    var reading by remember(pairing, session) { mutableStateOf(false) }
    var refreshing by remember(pairing, session) { mutableStateOf(false) }
    var request by remember(pairing, session) { mutableStateOf<ProtectionRequest?>(null) }
    var prompt by remember(pairing, session) { mutableStateOf<Channel<CharArray>?>(null) }
    val prompted = prompt

    LaunchedEffect(pairing, session, profileId, visible, refresh, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                reading = true
                try {
                    val current = decodeProtection(auth.driveProtection(session))
                    report = current
                    val age = System.currentTimeMillis() / 1000 - current.observedAt
                    issue = "Drive Protection readings may be out of date.".takeIf { age !in -60L..120L }
                    if (profileId != null) {
                        current.incidents.filter { !it.acknowledged && it.active }.forEach { incident ->
                            incident.toEvent(profileId, server, pairing.fingerprint)?.let(notifications::accept)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    issue = "Drive Protection report unavailable."
                } finally {
                    reading = false
                    refreshing = false
                }
                delay(if (visible) 4_000 else if (report == null) 60_000 else 12_000)
            }
        }
    }
    LaunchedEffect(pairing, session, visible, request, lifecycle) {
        val pending = request ?: return@LaunchedEffect
        if (!visible) {
            request = null
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val channel = Channel<CharArray>(1, onUndeliveredElement = { it.fill('\u0000') })
            val attempt = SshConnectAttempt()
            val permit = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && access() }
            try {
                controlIssue = null
                val body = withContext(Dispatchers.IO) {
                    SshTransport(context).driveProtectionControl(pairing, pending.action.command, pending.id, attempt,
                        permit) {
                        prompt = channel
                        try {
                            runBlocking { withTimeoutOrNull(75_000) { channel.receiveCatching().getOrNull() } }
                        } finally {
                            prompt = null
                        }
                    }
                }
                require(JSONObject(body).optBoolean("ok"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                controlIssue = "The change could not be confirmed. Check the current protection status."
            } finally {
                attempt.close()
                channel.cancel()
                prompt = null
                request = null
                refresh++
            }
        }
    }
    if (visible) {
        if (prompted != null) BackupAdministratorDialog(pairing.ssh?.username, { password ->
            if (password == null) prompted.close()
            else if (prompted.trySend(password).isFailure) password.fill('\u0000')
            if (prompt === prompted) prompt = null
        }, purpose = "drive protection")
    }
    return LiveProtection(report, controlIssue ?: issue, request != null, pairing.ssh != null && access(),
        refreshing = refreshing,
        refresh = {
            if (!refreshing && request == null) {
                controlIssue = null
                refreshing = true
                if (!reading) refresh++
            }
        },
        control = { action, id -> request = ProtectionRequest(action, id) })
}

private fun ProtectionIncident.toEvent(profile: String, server: String, fingerprint: String): ServerEvent? {
    val (type, recommendation) = when (risk) {
        "high" -> ServerEventType.DRIVE_PROTECTION_CRITICAL to "Inspect and replace the affected drive."
        "medium" -> ServerEventType.DRIVE_PROTECTION_MEDIUM to "Inspect the drive and plan a replacement."
        "low" -> ServerEventType.DRIVE_PROTECTION_LOW to "Review the drive and continue monitoring."
        else -> return null
    }
    val whenDue = shutdownAt?.takeIf { it in 1..253402300799L }?.let { "Shutdown scheduled for ${Instant.ofEpochSecond(it)}." }
    val message = listOfNotNull(drive, storage.takeIf { it.isNotEmpty() }?.joinToString()?.take(240),
        protectionRisk(risk), detail.takeIf { it.isNotBlank() }, recommendation, whenDue).joinToString(" · ")
    val scheduled = if (whenDue != null) ":scheduled" else ""
    return ServerEvent("drive-protection:$fingerprint:$id:$revision:$risk$scheduled", profile, server, type, message,
        firstSeen.coerceIn(0L, 253402300799L) * 1000, id, source = ServerEventSource.INDEPENDENT_MONITOR)
}
