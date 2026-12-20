package io.nexora.mock.extras

import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.design.*
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class PowerCommand(val wire: String, val label: String) {
    Restart("reboot", "Restart"), Shutdown("shutdown", "Shut down"),
}

internal data class PowerStatus(
    val hostname: String, val boot: String, val ticket: String,
    val restart: Boolean, val shutdown: Boolean, val operationId: String, val state: String, val reason: String,
) {
    fun permits(command: PowerCommand): Boolean =
        ticket.length == 32 && boot.isNotBlank() && when (command) {
            PowerCommand.Restart -> restart
            PowerCommand.Shutdown -> shutdown
        }

    companion object {
        fun decode(data: JSONObject): PowerStatus {
            val operation = data.optJSONObject("operation")
            return PowerStatus(data.getString("hostname"), data.getString("boot_id"), data.optString("request_id"),
                data.getBoolean("can_reboot"), data.getBoolean("can_shutdown"),
                operation?.optString("id").orEmpty(), operation?.optString("state").orEmpty(),
                operation?.optString("reason").orEmpty())
        }
    }
}

internal fun verifiedPowerReturn(action: String, previousBoot: String, currentBoot: String, observedOffline: Boolean): Boolean {
    val changedBoot = previousBoot.isNotBlank() && currentBoot.isNotBlank() && previousBoot != currentBoot
    return when (action) {
        "reboot" -> changedBoot
        "shutdown" -> changedBoot || observedOffline
        else -> false
    }
}

internal fun powerMessage(code: String?): String = when (code) {
    "package_update_active" -> "A package update is in progress."
    "nexora_maintenance_active", "raid_maintenance_active", "system_maintenance_active" -> "Server maintenance is in progress."
    "shutdown_inhibited" -> "A system shutdown inhibitor is active."
    "maintenance_status_unavailable" -> "The server could not verify that maintenance is clear."
    "power_operation_pending" -> "A power request is already in progress."
    "invalid_or_expired_power_request" -> "Confirmation expired. Open Power again and retry."
    "power_not_authorized" -> "The server has not authorized this power operation."
    else -> "The server did not confirm the power operation."
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun LivePowerSheet(
    hostname: String, pending: Boolean, message: String?, load: suspend () -> PowerStatus,
    onRequest: (PowerCommand, PowerStatus) -> Unit, onDismiss: () -> Unit,
) {
    var status by remember { mutableStateOf<PowerStatus?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<PowerCommand?>(null) }
    LaunchedEffect(Unit) {
        try {
            status = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = if ((error as? ApiFailure)?.status == 404) "Power controls require an updated server."
                else "Power availability could not be verified."
        }
    }
    NexoraBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Power", style = MaterialTheme.typography.titleLarge)
            Text(status?.hostname?.ifBlank { hostname } ?: hostname)
            MetricLabel("Connected · NetBird")
            message?.let { MetricLabel(it) }
            failure?.let { MetricLabel(it) }
            if (status != null && status?.ticket.isNullOrBlank() && !pending && message == null) {
                MetricLabel("Power operations unavailable")
            }
            PowerCommand.entries.forEach { action ->
                MotionOutlinedButton(onClick = { confirm = action }, modifier = Modifier.fillMaxWidth(),
                    enabled = !pending && status?.permits(action) == true) {
                    if (action == PowerCommand.Shutdown) DashIcon(DashGlyph.Power, MaterialTheme.colorScheme.onSurface, Modifier.size(18.dp))
                    else Text("↻", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.width(8.dp))
                    Text(action.label)
                }
            }
            MotionTextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Close") }
            Spacer(Modifier.height(16.dp))
        }
    }
    confirm?.let { action ->
        NexoraDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${action.label} server?") },
            text = { Text(if (action == PowerCommand.Restart) "Services will be temporarily unavailable while the server restarts."
                else "Services will become unavailable. You may need to physically power on the server again.") },
            dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = {
                PrimaryButton(onClick = {
                    confirm = null
                    status?.takeIf { it.permits(action) && !pending }?.let { verified ->
                        status = null
                        onRequest(action, verified)
                    }
                }) { Text(action.label) }
            },
        )
    }
}
