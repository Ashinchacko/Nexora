package io.nexora.mock.extras

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.formatNumber
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class LiveProcess(
    val name: String, val pid: Int, val start: String, val owner: String,
    val cpu: Double?, val rss: Long?,
    val bootId: String = "", val state: String = "", val control: String = "denied", val ownerUid: Long? = null,
) {
    val key: String get() = "$bootId:$pid:$start"

    val candidate: Boolean get() = control == "allowed" && bootId.isNotBlank() && pid > 1 &&
        state in actionableStates && (ownerUid ?: 0L) > 0L && (start.toLongOrNull() ?: 0L) > 0L

    fun canPerform(action: String): Boolean {
        if (!candidate) return false
        return when (action) {
            "resume" -> state == "T"
            "suspend" -> state != "T"
            "terminate", "force-terminate" -> true
            else -> false
        }
    }
}

private val actionableStates = setOf("S", "R", "D", "I", "T")

internal fun processStateLabel(code: String): String = when (code) {
    "R" -> "Running"
    "S" -> "Sleeping"
    "I" -> "Idle"
    "T", "t" -> "Stopped"
    "D" -> "Uninterruptible sleep"
    "Z" -> "Zombie"
    else -> "Unknown"
}

internal data class ProcessesUi(
    val rows: List<LiveProcess> = emptyList(), val timestampMs: Long? = null,
    val loading: Boolean = true, val error: String? = null,
)

internal fun decodeProcesses(data: JSONObject): ProcessesUi {
    val boot = data.optString("boot_id", "")
    val array = data.getJSONArray("processes")
    require(data.getInt("total") == array.length())
    val rows = List(array.length()) { index ->
        val row = array.getJSONObject(index)
        LiveProcess(
            row.getString("name"), row.getInt("pid").also { require(it > 0) },
            row.getLong("start_ticks").also { require(it >= 0) }.toString(), row.getString("owner"),
            row.optDouble("cpu_percent").takeIf { it.isFinite() && it >= 0 },
            if (row.isNull("rss_bytes")) null else row.getLong("rss_bytes").takeIf { it >= 0 },
            boot, row.optString("state", ""), row.optString("control", "denied"),
            row.optLong("owner_uid", -1L).takeIf { it >= 0 },
        )
    }
    require(rows.distinctBy(LiveProcess::pid).size == rows.size)
    return ProcessesUi(rows, data.getLong("timestamp_ms").also { require(it > 0) }, loading = false)
}

internal enum class ProcessSort { CPU, Memory }

internal fun processResults(rows: List<LiveProcess>, query: String, sort: ProcessSort, descending: Boolean): List<LiveProcess> {
    val needle = query.trim()
    val order = when (sort) {
        ProcessSort.CPU -> nullableOrder(descending, LiveProcess::cpu)
        ProcessSort.Memory -> nullableOrder(descending, LiveProcess::rss)
    }
    return rows.asSequence().filter {
        it.name.contains(needle, true) || it.owner.contains(needle, true) || it.pid.toString().contains(needle)
    }.sortedWith(order.thenBy(LiveProcess::pid)).toList()
}

private fun <T : Comparable<T>> nullableOrder(descending: Boolean, value: (LiveProcess) -> T?): Comparator<LiveProcess> {
    val order = if (descending) nullsLast(reverseOrder<T>()) else nullsLast(naturalOrder<T>())
    return compareBy(order, value)
}

@Composable
internal fun LiveProcessesScreen(
    state: ProcessesUi, modifier: Modifier = Modifier,
    onCheck: suspend (LiveProcess) -> String?,
    onAction: suspend (LiveProcess, String) -> String,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(ProcessSort.CPU) }
    var descending by rememberSaveable { mutableStateOf(true) }
    var selected by remember { mutableStateOf<LiveProcess?>(null) }
    var pending by remember { mutableStateOf(false) }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val rows = remember(state.rows, query, sort, descending) { processResults(state.rows, query, sort, descending) }
    Box(modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            item("title") {
                Text("Processes", style = MaterialTheme.typography.titleLarge)
                if (!state.loading && state.error == null) {
                    Text("${rows.size} matching", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item("search") { NexoraSearchBar(query, { query = it }, prompt = "Search name, user or PID") }
            item("sort") {
                NexoraSegments(
                    labels = ProcessSort.entries.map { it.name + if (sort != it) "" else if (descending) " ↓" else " ↑" },
                    selectedIndex = sort.ordinal,
                    onSelect = {
                        val next = ProcessSort.entries[it]
                        descending = next != sort || !descending
                        sort = next
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val status = state.error ?: when {
                state.loading && state.rows.isEmpty() -> "Collecting processes…"
                rows.isEmpty() -> "No matching processes"
                else -> null
            }
            if (status != null) item("status") { Text(status, style = MaterialTheme.typography.bodySmall) }
            items(rows, key = LiveProcess::key) { process ->
                ProcessCard(process, enabled = !pending && state.error == null, modifier = Modifier.fillMaxWidth().animateItem(
                    fadeInSpec = NexoraMotion.spec(NexoraMotion.Fast), placementSpec = NexoraMotion.placement,
                    fadeOutSpec = NexoraMotion.spec(NexoraMotion.Fast),
                )) {
                    selected = process
                }
            }
        }
        SnackbarHost(messages, Modifier.align(Alignment.BottomCenter))
    }

    selected?.let { original ->
        val current = state.rows.find { it.key == original.key && it.name == original.name && it.owner == original.owner && it.ownerUid == original.ownerUid }
        if (current == null || state.error != null) {
            LaunchedEffect(original.key) {
                selected = null
                scope.launch { messages.showSnackbar(state.error ?: "Process has exited or changed.") }
            }
        } else {
            ProcessActionsSheet(current, onCheck, onClose = { selected = null }) { action ->
                if (!pending && selected != null && current.canPerform(action)) {
                    selected = null
                    pending = true
                    scope.launch {
                        val message = try {
                            onAction(current, action)
                        } finally {
                            pending = false
                        }
                        messages.currentSnackbarData?.dismiss()
                        messages.showSnackbar(message)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProcessCard(process: LiveProcess, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val type = MaterialTheme.typography
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    ShadedCard(onClick = onClick, modifier = modifier, enabled = enabled) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(process.name.ifBlank { "Unavailable" }, Modifier.weight(1f), style = type.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("PID ${process.pid}", style = type.bodySmall, color = secondary)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${process.owner.ifBlank { "Unavailable" }} · ${processStateLabel(process.state)}",
                    Modifier.weight(1f), style = type.bodySmall, color = secondary)
                DashIcon(DashGlyph.Arrow, secondary, Modifier.size(17.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val cpu = process.cpu?.let { "${formatNumber(it)}%" } ?: "Unavailable"
                Text("CPU $cpu", style = type.labelMedium, modifier = Modifier.weight(1f))
                Text(formatBytes(process.rss), style = type.labelMedium)
            }
        }
    }
}
