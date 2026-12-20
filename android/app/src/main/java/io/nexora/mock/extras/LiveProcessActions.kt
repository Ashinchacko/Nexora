package io.nexora.mock.extras

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon

internal enum class ProcessAction(val verb: String, val label: String, val outline: String, val warning: String?) {
    Suspend("suspend", "Suspend process", "M8 5 V19 M16 5 V19", "Suspending pauses execution without terminating the process."),
    Resume("resume", "Resume process", "M6 4 L19 12 L6 20 Z", null),
    Terminate("terminate", "Terminate process", "M5 5 H19 V19 H5 Z", "This may interrupt the associated application or service."),
    Force("force-terminate", "Force terminate", DashGlyph.Alert.outline, "This stops the process without giving it a chance to save data."),
}

internal class ProcessConfirmation(val action: ProcessAction) {
    var acknowledged by mutableStateOf(false)
    private var active by mutableStateOf(true)
    val ready get() = active && (action != ProcessAction.Force || acknowledged)

    fun cancel() { active = false }

    fun confirm(process: LiveProcess, send: (String) -> Unit) {
        if (ready && process.canPerform(action.verb)) {
            active = false
            send(action.verb)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProcessActionsSheet(
    process: LiveProcess, onCheck: suspend (LiveProcess) -> String?, onClose: () -> Unit, onAction: (String) -> Unit,
) {
    var restriction by remember(process.key, process.control, process.candidate) {
        mutableStateOf<String?>(when {
            process.control == "services" -> "Protected system process · Manage in Services."
            process.control == "podman" -> "Protected system process · Manage in Podman."
            process.control == "protected" || process.ownerUid == 0L || process.pid == 1 ->
                "Protected system process. Use Terminal for privileged management."
            !process.candidate -> "Permission denied. Use Terminal for privileged management."
            else -> "Checking SSH access…"
        })
    }
    LaunchedEffect(process.key, process.control, process.candidate) {
        if (process.candidate) restriction = onCheck(process)
    }
    var confirmation by remember(process.key, process.control, process.candidate) { mutableStateOf<ProcessConfirmation?>(null) }
    val scheme = MaterialTheme.colorScheme
    NexoraBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(process.name, style = MaterialTheme.typography.titleLarge)
                Text("PID ${process.pid} · ${process.owner}", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                restriction?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant) }
            }
            ProcessAction.entries.forEach { action ->
                if (action == ProcessAction.Force) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                val destructive = action == ProcessAction.Force || action == ProcessAction.Terminate
                MotionTextButton(
                    onClick = {
                        if (action.warning == null) onAction(action.verb)
                        else confirmation = ProcessConfirmation(action)
                    },
                    enabled = restriction == null && process.canPerform(action.verb) && confirmation == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = if (destructive) scheme.error else scheme.onSurface),
                ) {
                    val path = remember(action) { PathParser().parsePathString(action.outline).toPath() }
                    val color = LocalContentColor.current
                    Canvas(Modifier.size(20.dp)) {
                        withTransform({ scale(size.width / 24, size.height / 24, pivot = Offset.Zero) }) {
                            drawPath(path, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(action.label, Modifier.weight(1f))
                }
            }
            MotionTextButton(onClick = onClose, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                DashIcon(DashGlyph.Close, LocalContentColor.current, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text("Close", Modifier.weight(1f))
            }
        }
    }

    confirmation?.let { dialog ->
        val action = dialog.action
        val dismiss = {
            dialog.cancel()
            confirmation = null
        }
        NexoraDialog(
            onDismissRequest = dismiss,
            title = { Text("${action.label}?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${process.name} (PID ${process.pid})")
                    Text(action.warning.orEmpty())
                    if (action == ProcessAction.Force) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                value = dialog.acknowledged, role = Role.Checkbox, onValueChange = { dialog.acknowledged = it },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = dialog.acknowledged, onCheckedChange = null)
                            Spacer(Modifier.width(10.dp))
                            Text("I understand unsaved data may be lost.")
                        }
                    }
                }
            },
            dismissButton = { MotionTextButton(onClick = dismiss) { Text("Cancel") } },
            confirmButton = {
                MotionTextButton(
                    onClick = { dialog.confirm(process, onAction) },
                    enabled = restriction == null && dialog.ready && process.canPerform(action.verb),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (action == ProcessAction.Suspend) scheme.primary else scheme.error,
                    ),
                ) { Text(action.label) }
            },
        )
    }
}
