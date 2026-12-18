package io.nexora.mock.apps.management

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.apps.data.*
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.SectionTitle
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import java.util.Locale

internal fun resourceGlyph(kind: ResourceKind) = when (kind) {
    ResourceKind.Container -> R.drawable.ic_apps_container
    ResourceKind.Pod -> R.drawable.ic_apps_pod
    ResourceKind.Image -> R.drawable.ic_apps_image
    ResourceKind.Volume -> R.drawable.ic_storage
    ResourceKind.Network -> R.drawable.ic_apps_network
}

internal fun inventoryLabel(kind: ResourceKind) = "${kind.name}s"

@Composable internal fun Page(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp), content = content)

@Composable internal fun Panel(content: @Composable ColumnScope.() -> Unit) = ShadedCard(
    modifier = Modifier.fillMaxWidth()
) { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }

@Composable
internal fun ResourceRow(
    resource: AppResource, state: AppsState, onOpen: (AppResource) -> Unit, modifier: Modifier = Modifier
) {
    val detail = if (lifecycle(resource)) resource.status.name
        else "${state.resources.count { resource.id in it.dependencies }} references"
    ShadedCard(
        onClick = { onOpen(resource) },
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ResourceIcon(resource.kind)
            Column(Modifier.weight(1f)) {
                Text(resource.name, style = MaterialTheme.typography.titleSmall)
                MetricLabel(detail)
            }
        }
    }
}

@Composable
internal fun ResourceIcon(kind: ResourceKind) {
    Box(
        modifier = Modifier.size(40.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true),
        contentAlignment = Alignment.Center
    ) {
        Icon(painterResource(resourceGlyph(kind)), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun ResourceDetail(
    state: AppsState,
    resource: AppResource,
    repository: AppsRepository,
    onOpen: (AppResource) -> Unit,
    onResult: (AppsResult) -> Unit
) {
    val users = state.resources.filter { resource.id in it.dependencies }
    val actions = applicableActions(state, resource)
    var menu by remember { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf<ResourceAction?>(null) }
    var confirmation by rememberSaveable { mutableStateOf("") }

    Panel {
        Text(when {
            lifecycle(resource) -> resource.status.name
            users.isEmpty() -> "Not referenced"
            else -> "In use by ${users.size} resources"
        })
        resource.image?.let { MetricLabel("Image: $it") }
        if (resource.sizeBytes > 0) {
            val size = if (resource.sizeBytes >= (1L shl 30)) "%.1f GiB".format(Locale.ROOT, resource.sizeBytes / 1073741824.0)
                else "${resource.sizeBytes / 1048576} MiB"
            MetricLabel("Demo size: $size")
        }
        if (resource.kind == ResourceKind.Volume) {
            MetricLabel("Mount: ${state.app(resource.appId)?.storagePath ?: "Unavailable"}")
        }
        if (users.isNotEmpty()) MetricLabel("Removal locked while referenced.")
        if (actions.isNotEmpty()) {
            Box {
                MotionOutlinedButton(onClick = { menu = true }) { Text("Resource actions") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    actions.forEach { action ->
                        DropdownMenuItem(text = { Text(action.name) }, onClick = {
                            menu = false
                            confirmation = ""
                            pending = action
                        })
                    }
                }
            }
        }
    }
    if (resource.dependencies.isNotEmpty()) {
        SectionTitle("Depends on")
        state.resources.filter { it.id in resource.dependencies }.forEach { ResourceRow(it, state, onOpen) }
    }
    if (users.isNotEmpty()) {
        SectionTitle("Used by")
        users.forEach { ResourceRow(it, state, onOpen) }
    }

    val action = pending ?: return
    val removing = action == ResourceAction.Remove
    val expected = "REMOVE ${resource.name}"
    NexoraDialog(
        onDismissRequest = { pending = null },
        title = { Text("${action.name} ${resource.name}?") },
        text = {
            if (removing) {
                OutlinedTextField(
                    confirmation, { confirmation = it.take(expected.length) },
                    label = { Text("Type $expected to confirm") }, singleLine = true
                )
            } else Text("This changes the simulated ${resource.kind.name.lowercase()} state.")
        },
        confirmButton = {
            MotionTextButton(
                enabled = action in actions && (!removing || confirmation == expected),
                onClick = {
                    pending = null
                    onResult(repository.resourceAction(resource.id, action, confirmation))
                },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = if (removing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            ) { Text(action.name) }
        },
        dismissButton = { MotionTextButton(onClick = { pending = null }) { Text("Cancel") } }
    )
}
