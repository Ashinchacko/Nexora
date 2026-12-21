package io.nexora.mock.apps.live

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.apps.store.ManagementActionRow
import io.nexora.mock.apps.store.ManagementGlyphs
import io.nexora.mock.apps.store.storeLineVector
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.attentionColor
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.shadedSurface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun JSONObject?.inventory(context: String, kind: PodmanKind): List<PodmanRow> =
    this?.optJSONArray("items").objects().mapNotNull { PodmanRow.decode(it, context, kind) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LivePodmanScreen(
    session: String, repository: LiveAppsRepository, onMessage: (String) -> Unit, onCheckUpdates: (String, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val holder = rememberSaveableStateHolder()
    var contextId by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(PodmanKind.Containers) }
    var detailsId by rememberSaveable { mutableStateOf<String?>(null) }
    var logsId by rememberSaveable { mutableStateOf<String?>(null) }
    var menuId by rememberSaveable { mutableStateOf<String?>(null) }
    var direction by remember { mutableIntStateOf(1) }
    var refresh by remember { mutableIntStateOf(0) }
    val revision by repository.inventoryRevision.collectAsStateWithLifecycle()
    val inventoryRefresh = refresh + revision
    var action by remember { mutableStateOf<PodmanAction?>(null) }
    var actionRow by remember { mutableStateOf<PodmanRow?>(null) }
    var busy by remember { mutableStateOf(false) }
    var resourceInput by remember { mutableStateOf<PodmanResourceInput?>(null) }
    var measuredVolume by remember(session) { mutableStateOf<Pair<Pair<String, String>, Long>?>(null) }

    fun checkImageUpdates(context: String) {
        menuId = null
        onCheckUpdates(context, "")
    }

    val statusLoad = rememberPodmanLoad(repository, session, PodmanRequest.status(), refresh, maxAgeMillis = 30_000)
    val status = statusLoad.value?.let { runCatching { PodmanStatus.decode(it) }.getOrNull() }
    val contexts = status?.takeIf(PodmanStatus::installed)?.contexts.orEmpty()
    val chosen = contexts.firstOrNull { it.id == contextId } ?: contexts.firstOrNull(PodmanContext::rootless) ?: contexts.firstOrNull()
    if (chosen == null) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            PodmanTitle("Containers")
            PodmanLoadHint(statusLoad, { refresh++ })
            PodmanSetupHint(status)
        }
        return
    }
    val inventory = rememberPodmanLoad(repository, session, PodmanRequest.inventory(chosen.id, kind),
        inventoryRefresh, maxAgeMillis = if (kind == PodmanKind.Containers) 8_000 else 60_000)
    val rows = remember(inventory.value, chosen.id, kind) { inventory.value.inventory(chosen.id, kind) }
    val active = detailsId?.let { id -> rows.firstOrNull { it.id == id } }
    val menu = menuId?.let { id -> rows.firstOrNull { it.id == id } }
    fun back() {
        direction = -1
        when {
            logsId != null -> logsId = null
            detailsId != null -> detailsId = null
            else -> kind = PodmanKind.Containers
        }
    }
    fun details(row: PodmanRow) {
        menuId = null
        direction = 1
        detailsId = row.id
    }
    fun logs(row: PodmanRow) {
        menuId = null
        direction = 1
        logsId = row.id
    }
    fun confirm(row: PodmanRow, planned: PodmanAction) {
        menuId = null
        actionRow = row
        action = planned
    }

    BackHandler(logsId != null || detailsId != null || kind != PodmanKind.Containers, ::back)
    val route = logsId?.let { "logs:$it" } ?: detailsId?.let { "details:$it" } ?: "list:${kind.path}"
    MotionDestination(route, direction, Modifier.fillMaxSize()) {
        holder.SaveableStateProvider("${chosen.id}:$route") {
            val log = logsId
            val detail = detailsId
            when {
                log != null -> PodmanLogs(session, repository, chosen, kind, log, rows.firstOrNull { it.id == log }?.name, ::back)
                detail != null -> PodmanResourceDetails(session, repository, chosen, kind, detail, active, inventoryRefresh,
                    ::back, { refresh++ }, ::confirm, ::logs,
                    { if (kind == PodmanKind.Images) checkImageUpdates(chosen.id) else onCheckUpdates(chosen.id, detail) },
                    busy || inventory.error != null,
                    measuredVolume?.takeIf { it.first == (chosen.id to detail) }?.second)
                else -> PodmanInventory(kind, rows, inventory, contexts, chosen, busy,
                    onBack = ::back, onContext = {
                        contextId = it
                        menuId = null
                        detailsId = null
                        logsId = null
                    }, onKind = {
                        direction = if (it == PodmanKind.Containers) -1 else 1
                        menuId = null
                        kind = it
                    }, onRefresh = { refresh++ }, onDetails = ::details, onMenu = { menuId = it.id },
                    onResourceInput = { resourceInput = it })
            }
        }
    }
    if (menu != null) {
        NexoraBottomSheet(onDismissRequest = { menuId = null }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(menu.name, style = MaterialTheme.typography.titleLarge)
                ManagementActionRow("View details", ManagementGlyphs.Info) { details(menu) }
                if (kind in setOf(PodmanKind.Containers, PodmanKind.Services)) {
                    ManagementActionRow("View logs", ManagementGlyphs.Info) { logs(menu) }
                }
                if (kind in setOf(PodmanKind.Containers, PodmanKind.Images)) {
                    ManagementActionRow("Check for updates", ManagementGlyphs.Update) {
                        menuId = null
                        if (kind == PodmanKind.Images) checkImageUpdates(chosen.id) else onCheckUpdates(chosen.id, menu.id)
                    }
                }
                MenuActions(menu, busy || inventory.error != null) { confirm(menu, it) }
            }
        }
    }
    val target = actionRow
    val planned = action
    if (target != null && planned != null) {
        NexoraDialog(
            onDismissRequest = { if (!busy) { action = null; actionRow = null } },
            title = { Text("${planned.label} ${target.name}?") },
            text = {
                Text(when {
                    planned == PodmanAction.Remove && kind == PodmanKind.Volumes ->
                        "Deleting this unused volume may permanently destroy application data."
                    planned == PodmanAction.Remove && kind in setOf(PodmanKind.Containers, PodmanKind.Pods) ->
                        "Remove this stopped resource? Its volumes and persistent data will be kept."
                    planned == PodmanAction.Remove -> "Remove this unused resource?"
                    planned == PodmanAction.Size -> "The server will calculate the size of the volume."
                    planned == PodmanAction.Start -> "Start this resource in the ${chosen.label} context?"
                    else -> "This can interrupt the workload and connected clients."
                })
            },
            confirmButton = {
                MotionTextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            val result = repository.transient(session, PodmanRequest.action(target.context, kind, target.id, planned))
                            if (planned == PodmanAction.Size) {
                                val size = result.long("size_bytes") ?: result.long("usage_bytes")
                                if (size == null) onMessage("The volume size is unavailable.")
                                else {
                                    measuredVolume = (target.context to target.id) to size
                                    details(target)
                                }
                            } else {
                                if (planned == PodmanAction.Remove && detailsId == target.id) detailsId = null
                                onMessage("Server verified the operation on ${target.name}.")
                            }
                        } catch (failure: Exception) {
                            val error = podmanError(failure)
                            onMessage("$error Could not verify the result. Refresh before retrying.")
                        } finally {
                            refresh++
                            busy = false
                            action = null
                            actionRow = null
                        }
                    }
                }) { Text(if (busy) "Working…" else planned.name) }
            },
            dismissButton = { MotionTextButton({ action = null; actionRow = null }, enabled = !busy) { Text("Cancel") } },
        )
    }
    val input = resourceInput
    if (input != null) {
        var value by remember(input, chosen.id) { mutableStateOf("") }
        val text = value.trim()
        NexoraDialog(
            onDismissRequest = { if (!busy) resourceInput = null },
            title = { Text(input.title) },
            text = {
                OutlinedTextField(value, { value = it.take(input.maxLength) }, singleLine = true,
                    label = { Text(if (input == PodmanResourceInput.PullImage) "Registry image reference" else "Name") })
            },
            confirmButton = {
                MotionTextButton(enabled = !busy && input.validValue(text), onClick = {
                    busy = true
                    scope.launch {
                        try {
                            repository.transient(session, PodmanRequest.resourceInput(chosen.id, input, text))
                            onMessage("Server verified the operation on $text.")
                            resourceInput = null
                        } catch (failure: Exception) {
                            onMessage(podmanError(failure))
                        } finally {
                            refresh++
                            busy = false
                        }
                    }
                }) { Text(input.title) }
            },
            dismissButton = { MotionTextButton({ resourceInput = null }, enabled = !busy) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PodmanInventory(
    kind: PodmanKind, rows: List<PodmanRow>, inventory: PodmanLoad,
    contexts: List<PodmanContext>, context: PodmanContext, busy: Boolean,
    onBack: () -> Unit, onContext: (String) -> Unit, onKind: (PodmanKind) -> Unit, onRefresh: () -> Unit,
    onDetails: (PodmanRow) -> Unit, onMenu: (PodmanRow) -> Unit, onResourceInput: (PodmanResourceInput) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LiveContainerFilter.All) }
    var sizeSort by rememberSaveable { mutableStateOf(false) }
    val input = PodmanResourceInput.entries.firstOrNull { it.kind == kind && it.path in context.resourceActions }
    val visible = remember(rows, query, kind, filter, sizeSort) {
        when (kind) {
            PodmanKind.Containers -> filteredContainers(rows, query, filter)
            PodmanKind.Images -> rows.filter {
                it.name.contains(query.trim(), true) || it.data.optJSONArray("tags").strings().any { tag ->
                    tag.contains(query.trim(), true)
                }
            }.let { matches ->
                if (sizeSort) matches.sortedByDescending { it.data.long("size_bytes") ?: -1 }
                else matches.sortedBy { it.name.lowercase() }
            }
            else -> rows.filter { it.name.contains(query.trim(), true) }.sortedBy { it.name.lowercase() }
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item("controls") {
            PodmanTitle(kind.label, if (kind == PodmanKind.Containers) null else onBack) { ResourcesMenu(kind, onKind) }
            PodmanContextPicker(contexts, context, onContext)
            NexoraSearchBar(query, { query = it }, prompt = "Search ${kind.path}")
            if (kind == PodmanKind.Containers) {
                NexoraSegments(
                    labels = LiveContainerFilter.entries.map { "${it.name} (${filteredContainers(rows, "", it).size})" },
                    selectedIndex = filter.ordinal, onSelect = { filter = LiveContainerFilter.entries[it] },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (input != null) MotionTextButton({ onResourceInput(input) }, enabled = !busy && inventory.error == null) {
                    Text(input.title)
                }
                if (kind == PodmanKind.Images) {
                    MotionTextButton({ sizeSort = !sizeSort }) { Text(if (sizeSort) "Sort by name" else "Sort by size") }
                }
                MotionTextButton(onRefresh, enabled = !busy) { Text("Refresh") }
            }
            PodmanLoadHint(inventory, onRefresh,
                empty = "No ${kind.path}${if (rows.isEmpty()) "." else " match the current filters."}".takeIf { visible.isEmpty() })
        }
        items(visible, key = PodmanRow::id) { row ->
            PodmanInventoryRow(kind, row, { onDetails(row) }, { onMenu(row) },
                Modifier.animateItem(NexoraMotion.spec(NexoraMotion.Fast), NexoraMotion.placement,
                    NexoraMotion.spec(NexoraMotion.Fast)))
        }
    }
}

@Composable
private fun PodmanInventoryRow(kind: PodmanKind, row: PodmanRow, onOpen: () -> Unit, onMenu: (() -> Unit)?, modifier: Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val icon = when (kind) {
        PodmanKind.Containers -> R.drawable.ic_apps_container
        PodmanKind.Services -> R.drawable.ic_services
        PodmanKind.Pods -> R.drawable.ic_apps_pod
        PodmanKind.Networks -> R.drawable.ic_apps_network
        else -> R.drawable.ic_apps_image
    }
    Row(modifier.fillMaxWidth().shadedSurface().padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.weight(1f).motionPress(interaction)
            .clickable(interaction, LocalIndication.current, role = Role.Button, onClickLabel = "View ${row.name}", onClick = onOpen)
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(painterResource(icon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(row.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val summary = when (kind) {
                    PodmanKind.Images -> listOfNotNull(row.data.long("size_bytes")?.let(::formatBytes),
                        displayTimestamp(row.data.string("created_at")), row.data.usageLabel()).joinToString(" · ")
                    PodmanKind.Volumes -> row.data.usageLabel()
                    PodmanKind.Networks -> row.data.string("driver")
                    PodmanKind.Pods -> listOfNotNull(row.state.nice(), row.data.long("member_count")?.let { "$it containers" })
                        .joinToString(" · ")
                    else -> if (row.health == "unhealthy") "Unhealthy" else row.state.nice()
                }
                if (!summary.isNullOrBlank()) Text(summary, style = MaterialTheme.typography.bodySmall,
                    color = if (row.health == "unhealthy" || row.state == "failed") attentionColor()
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (onMenu != null) MotionIconButton(onMenu, Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_more), "Actions for ${row.name}", Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun PodmanContextPicker(contexts: List<PodmanContext>, context: PodmanContext, onContext: (String) -> Unit, showOwner: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        if (contexts.size == 1) {
            Text(context.label, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            MotionTextButton({ expanded = true }) { Text((if (showOwner) context.label else context.id) + "  ▾") }
            DropdownMenu(expanded, { expanded = false }) {
                contexts.forEach { item ->
                    DropdownMenuItem(text = { Text(if (showOwner) item.label else item.id) }, onClick = { expanded = false; onContext(item.id) })
                }
            }
        }
    }
}

@Composable
private fun ResourcesMenu(kind: PodmanKind, onKind: (PodmanKind) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        MotionTextButton({ expanded = true }) { Text("Resources  ▾") }
        DropdownMenu(expanded, { expanded = false }) {
            PodmanKind.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, enabled = option != kind,
                    onClick = { expanded = false; onKind(option) })
            }
        }
    }
}

@Composable
internal fun PodmanTitle(title: String, onBack: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) MotionIconButton(onBack) { Icon(BackIcon, "Back") }
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        trailing()
    }
}

private val BackIcon = storeLineVector("Back") {
    moveTo(20f, 12f); lineTo(4f, 12f); lineTo(11f, 5f)
    moveTo(4f, 12f); lineTo(11f, 19f)
}

@Composable
private fun MenuActions(row: PodmanRow, disabled: Boolean, onAction: (PodmanAction) -> Unit) {
    PodmanAction.entries.filter { it.verb in row.actions }.forEach { action ->
        ManagementActionRow(action.label, ManagementGlyphs.Restart, enabled = !disabled) { onAction(action) }
    }
}

@Composable
private fun PodmanResourceDetails(
    session: String, repository: LiveAppsRepository, context: PodmanContext, kind: PodmanKind, id: String,
    fallback: PodmanRow?, refresh: Int, onBack: () -> Unit, onRefresh: () -> Unit,
    onAction: (PodmanRow, PodmanAction) -> Unit, onLogs: (PodmanRow) -> Unit, onCheck: () -> Unit, disabled: Boolean,
    measuredBytes: Long?,
) {
    val detail = rememberPodmanLoad(repository, session, PodmanRequest.detail(context.id, kind, id), refresh, maxAgeMillis = 8_000)
    val row = detail.value?.let { PodmanRow.decode(it, context.id, kind) } ?: fallback
    val stats = if (kind == PodmanKind.Containers && row?.state == "running") {
        rememberPodmanLoad(repository, session, PodmanRequest.stats(context.id, id),
            refresh, pollMillis = 5_000, transient = true)
    } else null
    val related = if (kind != PodmanKind.Containers && row?.data?.optJSONArray("container_ids").strings().isNotEmpty()) {
        rememberPodmanLoad(repository, session, PodmanRequest.inventory(context.id, PodmanKind.Containers), maxAgeMillis = 30_000)
            .value.inventory(context.id, PodmanKind.Containers).associate { it.id to it.name }
    } else emptyMap()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item("title") {
            PodmanTitle(row?.name ?: kind.label, onBack) { MotionTextButton(onRefresh) { Text("Refresh") } }
            PodmanLoadHint(detail, onRefresh, "Resource unavailable.".takeIf { row == null })
        }
        if (row != null) {
            item("overview") { DetailsPanel("Overview", resourceDetails(kind, row, context, related, measuredBytes)) }
            if (kind == PodmanKind.Containers) {
                item("statistics") {
                    val values = stats?.value
                    DetailsPanel("Resource usage", mapOf(
                        "CPU" to values?.double("cpu_percent")?.let { "%.1f%%".format(it) },
                        "RAM" to values?.long("memory_bytes")?.let(::formatBytes),
                        "Memory limit" to (values?.long("memory_limit_bytes") ?: row.data.long("memory_limit_bytes"))
                            ?.let(::formatBytes),
                        "Network input" to values?.long("network_input_bytes")?.let(::formatBytes),
                        "Network output" to values?.long("network_output_bytes")?.let(::formatBytes),
                        "Storage reads" to values?.long("block_input_bytes")?.let(::formatBytes),
                        "Storage writes" to values?.long("block_output_bytes")?.let(::formatBytes),
                    ), showMissing = true)
                    if (stats != null) PodmanLoadHint(stats)
                }
                item("networks") {
                    val ports = row.data.optJSONArray("ports").objects().map { port ->
                        val protocol = port.string("protocol")?.let { "/$it" }.orEmpty()
                        val host = listOfNotNull(port.string("host_ip"), port.long("host_port")?.toString()).joinToString(":")
                        "$host → ${port.long("container_port") ?: "?"}$protocol"
                    }
                    DetailsPanel("Network bindings", mapOf(
                        "Networks" to row.data.optJSONArray("networks").strings().joinToString(", "),
                        "Published ports" to ports.joinToString("\n"),
                    ))
                }
                item("storage") {
                    val mounts = row.data.optJSONArray("mounts").objects().map { mount ->
                        val kindLabel = when (mount.string("type")) { "bind" -> "Bind mount"; "volume" -> "Named volume"; else -> "Mount" }
                        listOfNotNull(kindLabel, mount.string("name"), mount.string("destination"),
                            "Read-only".takeIf { mount.optBoolean("read_only") }).joinToString(" · ")
                    }
                    DetailsPanel("Mounted storage", mapOf("Mounts" to mounts.joinToString("\n")))
                }
            }
            item("actions") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MenuActions(row, disabled || detail.error != null) { onAction(row, it) }
                    if (kind in setOf(PodmanKind.Containers, PodmanKind.Services)) {
                        ManagementActionRow("View logs", ManagementGlyphs.Info) { onLogs(row) }
                    }
                    if (kind in setOf(PodmanKind.Containers, PodmanKind.Images)) {
                        ManagementActionRow("Check for updates", ManagementGlyphs.Update, onClick = onCheck)
                    }
                }
            }
        }
    }
}

private fun resourceDetails(
    kind: PodmanKind, row: PodmanRow, context: PodmanContext, related: Map<String, String>, measuredBytes: Long?,
): Map<String, String?> {
    val data = row.data
    val values = linkedMapOf<String, String?>("ID" to row.id, "Runtime" to context.label, "State" to row.state.nice())
    val listedMembers = data.optJSONArray("members").objects().mapNotNull { member ->
        val name = member.string("name") ?: member.string("id") ?: return@mapNotNull null
        listOfNotNull(name, member.string("state")?.nice()).joinToString(" · ")
    }
    val containers = listedMembers.ifEmpty {
        data.optJSONArray("container_ids").strings().map { related[it] ?: it }
    }.joinToString("\n")
    when (kind) {
        PodmanKind.Containers -> values.putAll(mapOf(
            "Image" to row.image, "Image ID" to data.string("image_id"), "Image digest" to data.string("digest"), "Health" to row.health?.nice(),
            "Created" to displayTimestamp(data.string("created_at")), "Uptime" to data.long("uptime_seconds")?.let(::displayUptime),
            "Restart count" to data.long("restart_count")?.toString(), "Restart policy" to data.string("restart_policy"),
            "Tag" to data.string("tag"), "Service" to data.string("service"),
        ))
        PodmanKind.Services -> values.putAll(mapOf(
            "Description" to data.string("description"), "Active state" to data.string("active_state")?.nice(),
            "Substate" to data.string("sub_state")?.nice(), "Quadlet source" to data.string("source"),
            "systemd scope" to data.string("scope")?.nice(),
            "Pod" to data.string("pod_id"), "Containers" to containers,
        ))
        PodmanKind.Pods -> values.putAll(mapOf("Service" to data.string("service"),
            "Member count" to data.long("member_count")?.toString(), "Containers" to containers))
        PodmanKind.Images -> values.putAll(mapOf(
            "Repository" to data.string("repository"), "Tag" to data.string("tag"),
            "Tags" to data.optJSONArray("tags").strings().joinToString("\n"), "Digest" to data.string("digest"),
            "Created" to displayTimestamp(data.string("created_at")),
            "Size" to data.long("size_bytes")?.let(::formatBytes), "Usage" to data.usageLabel(), "Containers" to containers,
        ))
        PodmanKind.Volumes -> values.putAll(mapOf("Driver" to data.string("driver"), "Mount location" to data.string("mountpoint"),
            "Usage" to data.usageLabel(),
            "Size" to (measuredBytes ?: data.long("size_bytes") ?: data.long("usage_bytes"))?.let(::formatBytes),
            "Containers" to containers))
        PodmanKind.Networks -> values.putAll(mapOf(
            "Driver" to data.string("driver"),
            "Subnets" to data.optJSONArray("subnets").objects().mapNotNull { it.string("subnet") }.joinToString("\n"),
            "Gateways" to data.optJSONArray("subnets").objects().mapNotNull { it.string("gateway") }.joinToString("\n"),
            "Containers" to containers,
        ))
    }
    return values
}

private fun JSONObject.usageLabel(): String? = when {
    optJSONArray("container_ids")?.length()?.let { it > 0 } == true || opt("in_use") == true -> "In use"
    has("container_ids") || opt("in_use") == false -> "Unused"
    else -> null
}

@Composable
internal fun DetailsPanel(title: String, data: Map<String, String?>, showMissing: Boolean = false) {
    Column(Modifier.fillMaxWidth().shadedSurface().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        val present = data.filterValues { showMissing || !it.isNullOrBlank() }
        if (present.isEmpty()) Text("Unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant)
        present.forEach { (label, value) ->
            Column {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SelectionContainer { Text(value ?: "Unavailable", style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
private fun PodmanLogs(
    session: String, repository: LiveAppsRepository, context: PodmanContext, kind: PodmanKind, id: String,
    name: String?, onBack: () -> Unit,
) {
    val android = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    val logs = rememberPodmanLoad(repository, session, PodmanRequest.logs(context.id, kind, id), refresh,
        transient = true)
    val lines = remember(logs.value, query) {
        logs.value?.optJSONArray("lines").objects().mapNotNull { line ->
            val message = line.string("message") ?: return@mapNotNull null
            listOfNotNull(displayTimestamp(line.string("timestamp")), message).joinToString("  ")
        }.filter { it.contains(query.trim(), true) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        PodmanTitle("Recent logs", onBack) { MotionTextButton({ refresh++ }) { Text("Refresh") } }
        if (name != null) Text(name, style = MaterialTheme.typography.titleMedium)
        NexoraSearchBar(query, { query = it }, prompt = "Search logs")
        if (logs.value?.optBoolean("truncated") == true) {
            Text("Only the most recent bounded log output is shown.", style = MaterialTheme.typography.bodySmall)
        }
        PodmanLoadHint(logs, { refresh++ }, if (lines.isEmpty()) "No matching recent logs." else null)
        if (lines.isNotEmpty()) {
            MotionTextButton(onClick = {
                android.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("Podman logs", lines.joinToString("\n").take(64 * 1024))
                )
            }) { Text("Copy visible logs") }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(lines) { line ->
                SelectionContainer {
                    Text(line, Modifier.fillMaxWidth().shadedSurface().padding(8.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun String.nice() = replace('_', ' ').replaceFirstChar { it.titlecase() }
private fun displayTimestamp(value: String?): String? = value?.let {
    runCatching {
        DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.parse(it))
    }.getOrDefault(it)
}
private fun displayUptime(seconds: Long): String = when {
    seconds >= 86_400 -> "${seconds / 86_400}d ${seconds / 3600 % 24}h"
    seconds >= 3600 -> "${seconds / 3600}h ${seconds / 60 % 60}m"
    seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds}s"
}
