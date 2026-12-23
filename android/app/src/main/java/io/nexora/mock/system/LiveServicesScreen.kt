package io.nexora.mock.system

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.auth.ApiFailure
import io.nexora.mock.design.*
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class ServicesUi(val units: List<LiveUnit> = emptyList(), val loading: Boolean = true, val error: String? = null)

internal data class LiveUnit(
    val id: String, val description: String, val load: String, val active: String, val sub: String,
    val file: String, val status: String, val pid: Long?, val since: Instant?, val actions: List<String>,
)

internal fun decodeServices(data: JSONObject): List<LiveUnit> {
    val rows = data.getJSONArray("services")
    return List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val actions = row.optJSONArray("allowed_actions")
        LiveUnit(
            row.getString("id"), row.optString("description"), row.optString("load_state"),
            row.optString("active_state"), row.optString("sub_state"), row.optString("unit_file_state"),
            row.getString("status"), row.optLong("main_pid").takeIf { it > 0 },
            row.optLong("activated_at").takeIf { it > 0 }?.let(Instant::ofEpochSecond),
            List(actions?.length() ?: 0) { actions!!.getString(it) }.filter { it in commands },
        )
    }.also { require(it.distinctBy(LiveUnit::id).size == it.size) }
}

private val commands = setOf("start", "stop", "restart", "reload")
private val filters = listOf("All", "Running", "Failed", "Stopped")
private val sorts = listOf("Name ↑", "Name ↓", "Status")
private val transitional = setOf("activating", "deactivating", "reloading", "refreshing")

internal fun serviceResults(units: List<LiveUnit>, filter: String, query: String, sort: String): List<LiveUnit> {
    val matches = units.filter {
        (filter == "All" || it.status.equals(filter, true)) &&
            (it.id.contains(query.trim(), true) || it.description.contains(query.trim(), true))
    }
    return when (sort) {
        "Name ↓" -> matches.sortedByDescending(LiveUnit::id)
        "Status" -> matches.sortedWith(compareBy(LiveUnit::status, LiveUnit::id))
        else -> matches.sortedBy(LiveUnit::id)
    }
}

@Composable
internal fun LiveServicesScreen(
    state: ServicesUi, modifier: Modifier, selected: String?, failedOnly: Boolean,
    onInspect: (String) -> Unit, onAction: suspend (String, String) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(if (failedOnly) "Failed" else "All") }
    var sort by rememberSaveable { mutableStateOf(sorts.first()) }
    var sortOpen by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val request: (String, String) -> Unit = { id, operation -> confirm = id to operation }

    confirm?.let { (id, action) ->
        NexoraDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${action.replaceFirstChar(Char::uppercaseChar)} $id?") },
            text = { Text("This changes the running service on your server.") },
            dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = {
                PrimaryButton(onClick = {
                    confirm = null
                    busy = true
                    result = ""
                    scope.launch {
                        try {
                            onAction(id, action)
                            result = "Systemd operation completed. Refreshing status."
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            result = when ((e as? ApiFailure)?.status) {
                                403 -> "This operation is protected or has not been authorized."
                                504 -> "The job may still be running. Check the refreshed status."
                                409 -> "Systemd declined the action or another job is running."
                                else -> "Could not complete the operation."
                            }
                        } finally {
                            busy = false
                        }
                    }
                }, enabled = state.error == null && state.units.any { it.id == id && action in it.actions }) { Text("Confirm") }
            },
        )
    }

    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (result.isNotEmpty()) item { MetricLabel(result) }
        if (selected == null) {
            item { Text("Services", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold) }
            item { NexoraSegments(filters, filters.indexOf(filter), { filter = filters[it] }) }
            item { NexoraSearchBar(query, { query = it }, prompt = "Search services") }
            item {
                Box {
                    MotionOutlinedButton(onClick = { sortOpen = true }) { Text("Sort: $sort ▾") }
                    DropdownMenu(sortOpen, { sortOpen = false }) {
                        sorts.forEach { option ->
                            DropdownMenuItem(text = { Text(option) }, onClick = { sort = option; sortOpen = false })
                        }
                    }
                }
            }
        }
        val problem = state.error ?: if (state.loading) "Loading services…" else null
        if (problem != null) item { Text(problem) }
        if (problem != null && state.units.isEmpty()) return@LazyColumn
        if (selected != null) {
            val unit = state.units.find { it.id == selected }
            if (unit == null) item { Text("Service unavailable") }
            else item { UnitDetails(unit, busy || state.error != null, request) }
        } else {
            val units = serviceResults(state.units, filter, query, sort)
            item { Text("${units.size} shown", style = MaterialTheme.typography.labelMedium) }
            if (units.isEmpty()) item { Text("No matching services") }
            items(units, key = LiveUnit::id) { unit ->
                UnitCard(unit, busy, Modifier.animateItem(placementSpec = NexoraMotion.placement), onInspect, request)
            }
        }
    }
}

@Composable private fun UnitCard(
    unit: LiveUnit, busy: Boolean, modifier: Modifier, onInspect: (String) -> Unit, onAction: (String, String) -> Unit,
) {
    var menu by remember(unit.id) { mutableStateOf(false) }
    ShadedCard(onClick = { onInspect(unit.id) }, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 10.dp, top = 8.dp, end = 2.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true),
                contentAlignment = Alignment.Center) {
                DashIcon(DashGlyph.Services, MaterialTheme.colorScheme.onSurface, Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(unit.id, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(unit.description.ifBlank { "Description unavailable" }, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                UnitStatus(unit)
            }
            Box {
                MotionIconButton(enabled = !busy, onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_more), "Actions for ${unit.id}", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f })
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("View details") }, onClick = { menu = false; onInspect(unit.id) })
                    unit.actions.forEach { action ->
                        DropdownMenuItem(text = { Text(action.replaceFirstChar(Char::uppercaseChar)) },
                            onClick = { menu = false; onAction(unit.id, action) })
                    }
                    if (unit.actions.isEmpty()) DropdownMenuItem(text = { Text("Read only") }, enabled = false, onClick = {})
                }
            }
        }
    }
}

@Composable private fun UnitStatus(unit: LiveUnit) {
    val label = when (unit.status) {
        "running" -> "● Running"
        "stopped" -> "○ Stopped"
        "failed" -> "! Failed"
        "active_exited" -> "Active (exited)"
        else -> unit.status.replaceFirstChar(Char::uppercaseChar)
    }
    val color = when (unit.status) {
        "running" -> MaterialTheme.colorScheme.primary
        "failed" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (unit.status in transitional) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.dp)
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable private fun UnitDetails(unit: LiveUnit, busy: Boolean, onAction: (String, String) -> Unit) {
    var tab by rememberSaveable(unit.id) { mutableIntStateOf(0) }
    Text(unit.id, style = MaterialTheme.typography.titleLarge)
    UnitStatus(unit)
    NexoraSegments(listOf("Overview", "Logs"), tab, { tab = it })
    if (tab == 1) {
        Text("Service logs unavailable. The server does not expose journal access.")
        return
    }
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(unit.description.ifBlank { "Description unavailable" })
            MetricLabel("Load state · ${unit.load.ifBlank { "Unavailable" }}")
            MetricLabel("Active state · ${unit.active.ifBlank { "Unavailable" }}")
            MetricLabel("Substate · ${unit.sub.ifBlank { "Unavailable" }}")
            MetricLabel("Startup · ${unit.file.ifBlank { "Unavailable" }}")
            MetricLabel("PID · ${unit.pid ?: "Unavailable"}")
            val stamp = unit.since?.let {
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(it)
            }
            MetricLabel("Activated · ${stamp ?: "Unavailable"}")
            val minutes = unit.since?.let { Duration.between(it, Instant.now()).toMinutes().coerceAtLeast(0) }
            MetricLabel("Runtime · ${minutes?.let { "${it / 60}h ${it % 60}m" } ?: "Unavailable"}")
        }
    }
    if (unit.actions.isEmpty()) MetricLabel("Runtime management unavailable for this unit")
    unit.actions.forEach { action ->
        MotionOutlinedButton(onClick = { onAction(unit.id, action) }, enabled = !busy) {
            Text(action.replaceFirstChar(Char::uppercaseChar))
        }
    }
}
