package io.nexora.mock.apps.management

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.R
import io.nexora.mock.apps.data.*
import io.nexora.mock.apps.store.ManagementActionRow
import io.nexora.mock.apps.store.ManagementGlyphs
import io.nexora.mock.apps.store.storeLineVector
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.attentionColor
import io.nexora.mock.design.shadedSurface

private val inventoryKinds = listOf(ResourceKind.Pod, ResourceKind.Image, ResourceKind.Volume, ResourceKind.Network)

@Composable
fun PodmanPane(repository: AppsRepository, modifier: Modifier = Modifier, onMessage: (String) -> Unit) {
    val state by repository.state.collectAsStateWithLifecycle()
    var inventory by rememberSaveable { mutableStateOf<ResourceKind?>(null) }
    var resourceTrail by rememberSaveable { mutableStateOf(arrayOf<String>()) }
    var logsId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailsId by rememberSaveable { mutableStateOf<String?>(null) }
    var menuId by rememberSaveable { mutableStateOf<String?>(null) }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ContainerFilter.All) }
    var direction by remember { mutableIntStateOf(1) }

    val containers = remember(state.resources) { state.resources.filter { it.kind == ResourceKind.Container } }
    val resource = state.resources.find { it.id == resourceTrail.lastOrNull() }
    val logsContainer = containers.find { it.id == logsId }
    val selected = containers.find { it.id == menuId }
    val removing = containers.find { it.id == removeId }

    fun back() {
        direction = -1
        when {
            logsId != null -> logsId = null
            detailsId != null -> detailsId = null
            resourceTrail.isNotEmpty() -> resourceTrail = resourceTrail.dropLast(1).toTypedArray()
            else -> inventory = null
        }
    }
    fun openResource(item: AppResource) {
        if (item.kind == ResourceKind.Container) {
            menuId = item.id
        } else {
            direction = 1
            val previous = resourceTrail.indexOf(item.id)
            resourceTrail = if (previous < 0) resourceTrail + item.id else resourceTrail.take(previous + 1).toTypedArray()
        }
    }
    fun runAction(container: AppResource, action: ResourceAction, confirmation: String = "") {
        val result = repository.resourceAction(container.id, action, confirmation)
        if (!result.success) onMessage(result.message)
        else if (action == ResourceAction.Restart) onMessage("${container.name} restarted.")
        else if (action == ResourceAction.Remove) onMessage("${container.name} removed.")
    }

    BackHandler(logsId != null || detailsId != null || resourceTrail.isNotEmpty() || inventory != null) { back() }
    val currentInventory = inventory
    val route = when {
        logsId != null -> "logs:$logsId"
        detailsId != null -> "details:$detailsId"
        resourceTrail.isNotEmpty() -> "resource:${resourceTrail.last()}"
        currentInventory != null -> "inventory:${currentInventory.name}"
        else -> "containers"
    }
    MotionDestination(route, direction, modifier = modifier) {
        when {
            logsId != null -> Page(Modifier) {
                PodmanTitle("Container logs", onBack = ::back)
                if (logsContainer == null) {
                    MetricLabel("This container no longer exists.")
                } else {
                    Text(logsContainer.name, style = MaterialTheme.typography.titleMedium)
                    Panel {
                        MetricLabel("App events")
                        val logs = state.logs.filter { it.appId == logsContainer.appId }.takeLast(12)
                        if (logs.isEmpty()) MetricLabel("No app events yet.")
                        logs.asReversed().forEach { MetricLabel("${timeLabel(it.at)}  ${it.message}") }
                    }
                }
            }
            detailsId != null -> Page(Modifier) {
                val container = containers.find { it.id == detailsId }
                PodmanTitle(container?.name ?: "Container details", onBack = ::back)
                if (container == null) MetricLabel("This container no longer exists.")
                else ResourceDetail(state, container, repository, ::openResource) { result ->
                    if (result.success && repository.state.value.resources.none { it.id == container.id }) back()
                    onMessage(result.message)
                }
            }
            resourceTrail.isNotEmpty() -> key(resourceTrail.last()) {
                Page(Modifier) {
                    PodmanTitle(resource?.name ?: "Resource", onBack = ::back)
                    if (resource == null) {
                        MetricLabel("This resource no longer exists.")
                    } else {
                        ResourceDetail(state, resource, repository, ::openResource) { result ->
                            if (result.success && repository.state.value.resources.none { it.id == resource.id }) back()
                            onMessage(result.message)
                        }
                    }
                }
            }
            currentInventory != null -> ResourceInventory(currentInventory, state, ::back, ::openResource)
            else -> ContainerList(
                containers, query, { query = it }, filter, { filter = it },
                { direction = 1; inventory = it }, { menuId = it }, Modifier
            )
        }
    }
    if (selected != null) {
        ContainerActionSheet(
            state, selected,
            onDismiss = { menuId = null },
            onAction = { action ->
                menuId = null
                if (action == ResourceAction.Remove) removeId = selected.id else runAction(selected, action)
            },
            onLogs = { direction = 1; menuId = null; logsId = selected.id },
            onDetails = { direction = 1; menuId = null; detailsId = selected.id }
        )
    }
    if (removing != null) {
        val blocked = removalBlock(state, removing)
        NexoraDialog(
            onDismissRequest = { removeId = null },
            title = { Text("Remove ${removing.name}?") },
            text = { Text(blocked ?: "Associated volumes and app data will be kept.") },
            confirmButton = {
                MotionTextButton(enabled = blocked == null, onClick = {
                    removeId = null
                    runAction(removing, ResourceAction.Remove, "REMOVE ${removing.name}")
                }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("Remove")
                }
            },
            dismissButton = { MotionTextButton(onClick = { removeId = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ContainerList(
    containers: List<AppResource>,
    query: String,
    onQuery: (String) -> Unit,
    filter: ContainerFilter,
    onFilter: (ContainerFilter) -> Unit,
    onInventory: (ResourceKind) -> Unit,
    onMenu: (String) -> Unit,
    modifier: Modifier
) {
    var resourcesOpen by remember { mutableStateOf(false) }
    val visible = remember(containers, query, filter) { searchContainers(containers, query, filter) }
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item(key = "container-controls") {
            PodmanTitle("Containers") {
                Box {
                    MotionTextButton(
                        onClick = { resourcesOpen = true },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Resources")
                        Spacer(Modifier.width(4.dp))
                        Icon(PodmanGlyphs.Dropdown, null, Modifier.size(16.dp))
                    }
                    DropdownMenu(expanded = resourcesOpen, onDismissRequest = { resourcesOpen = false }) {
                        inventoryKinds.forEach { kind ->
                            DropdownMenuItem(
                                text = { Text(inventoryLabel(kind)) },
                                leadingIcon = { Icon(painterResource(resourceGlyph(kind)), null) },
                                onClick = { resourcesOpen = false; onInventory(kind) }
                            )
                        }
                    }
                }
            }
            NexoraSearchBar(query, onQuery, prompt = "Search containers")
            NexoraSegments(
                labels = ContainerFilter.entries.map { option ->
                    "${option.name} (${containers.count { option.includes(it.status) }})"
                },
                selectedIndex = filter.ordinal,
                onSelect = { onFilter(ContainerFilter.entries[it]) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
            )
        }
        if (visible.isEmpty()) {
            item(key = "empty-containers") {
                val message = when {
                    containers.isEmpty() -> "No containers yet."
                    query.isNotBlank() -> "No containers match your search."
                    else -> "No ${filter.name.lowercase()} containers."
                }
                Box(Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).padding(vertical = 12.dp)) { MetricLabel(message) }
            }
        }
        items(visible, key = { "container:${it.id}" }) { container ->
            Row(
                modifier = Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast)).fillMaxWidth().shadedSurface()
                    .padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ResourceIcon(container.kind)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        container.name, style = MaterialTheme.typography.titleSmall
                    )
                    ContainerStatus(container.status)
                }
                MotionIconButton(onClick = { onMenu(container.id) }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_more), "Actions for ${container.name}",
                        modifier = Modifier.size(22.dp), tint = colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ResourceInventory(
    kind: ResourceKind, state: AppsState, onBack: () -> Unit, onOpen: (AppResource) -> Unit
) {
    val rows = remember(kind, state.resources) { state.resources.filter { it.kind == kind } }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "inventory-title") { PodmanTitle(inventoryLabel(kind), onBack = onBack) }
        if (rows.isEmpty()) {
            item(key = "empty-inventory") {
                Box(Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) { MetricLabel("No ${inventoryLabel(kind).lowercase()}.") }
            }
        }
        items(rows, key = { "resource:${it.id}" }) { ResourceRow(it, state, onOpen, Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement, NexoraMotion.spec(NexoraMotion.Fast))) }
    }
}

@Composable
private fun PodmanTitle(title: String, onBack: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            MotionIconButton(onClick = onBack) { Icon(PodmanGlyphs.Back, "Back", tint = MaterialTheme.colorScheme.primary) }
        }
        Text(title, modifier = Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        trailing()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContainerActionSheet(
    state: AppsState,
    container: AppResource,
    onDismiss: () -> Unit,
    onAction: (ResourceAction) -> Unit,
    onLogs: () -> Unit,
    onDetails: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val allowed = applicableActions(state, container)
    val startStop = when (container.status) {
        AppStatus.Stopped, AppStatus.Failed -> ResourceAction.Start
        AppStatus.Running, AppStatus.Paused -> ResourceAction.Stop
        AppStatus.Installing -> null
    }
    val blocked = removalBlock(state, container)
    NexoraBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ResourceIcon(container.kind)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        container.name, style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() }, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    ContainerStatus(container.status)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            if (startStop != null) {
                ManagementActionRow(
                    startStop.name, if (startStop == ResourceAction.Start) PodmanGlyphs.Start else PodmanGlyphs.Stop,
                    enabled = startStop in allowed, color = colors.onSurface, iconColor = colors.primary
                ) { onAction(startStop) }
            }
            if (ResourceAction.Restart in allowed) {
                ManagementActionRow("Restart", ManagementGlyphs.Restart, color = colors.onSurface, iconColor = colors.primary) {
                    onAction(ResourceAction.Restart)
                }
            }
            allowed.filter { it == ResourceAction.Pause || it == ResourceAction.Resume }.forEach { action ->
                ManagementActionRow(action.name, ManagementGlyphs.Restart, onClick = { onAction(action) })
            }
            ManagementActionRow("View details", ManagementGlyphs.Info, onClick = onDetails)
            ManagementActionRow("View logs", PodmanGlyphs.Logs, color = colors.onSurface, iconColor = colors.primary, onClick = onLogs)
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            ManagementActionRow("Remove", ManagementGlyphs.Remove, enabled = blocked == null, color = colors.error) {
                onAction(ResourceAction.Remove)
            }
            if (blocked != null) {
                Box(Modifier.padding(horizontal = 12.dp)) { MetricLabel(blocked) }
            }
        }
    }
}

@Composable
private fun ContainerStatus(status: AppStatus) {
    val color = statusColor(status)
    MotionDestination(status, direction = 0, duration = NexoraMotion.Fast) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.size(7.dp).background(color, CircleShape))
            Text(status.name, style = MaterialTheme.typography.bodySmall, color = color)
        }
    }
}

@Composable
private fun statusColor(status: AppStatus) = when (status) {
    AppStatus.Running -> MaterialTheme.colorScheme.onSurface
    AppStatus.Failed -> attentionColor(critical = true)
    AppStatus.Installing -> attentionColor()
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private object PodmanGlyphs {
    val Back = storeLineVector("Back") {
        moveTo(19f, 12f); lineTo(5f, 12f)
        moveTo(12f, 5f); lineTo(5f, 12f); lineTo(12f, 19f)
    }
    val Dropdown = storeLineVector("Dropdown") {
        moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f)
    }
    val Start = storeLineVector("Start") {
        moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close()
    }
    val Stop = storeLineVector("Stop") {
        moveTo(6f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(6f, 18f); close()
    }
    val Logs = storeLineVector("Logs") {
        moveTo(6f, 3f); lineTo(14f, 3f); lineTo(19f, 8f); lineTo(19f, 21f); lineTo(6f, 21f); close()
        moveTo(14f, 3f); lineTo(14f, 8f); lineTo(19f, 8f)
        moveTo(9f, 12f); lineTo(16f, 12f)
        moveTo(9f, 16f); lineTo(16f, 16f)
    }
}
