package io.nexora.mock.extras

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.formatNumber
import org.json.JSONObject

internal data class LiveProcess(
    val name: String, val pid: Int, val start: String, val owner: String,
    val cpu: Double?, val rss: Long?, val state: String,
) {
    val key: String get() = "$pid:$start"
}

internal data class ProcessesUi(
    val rows: List<LiveProcess> = emptyList(), val timestampMs: Long? = null,
    val loading: Boolean = true, val error: String? = null,
)

internal fun decodeProcesses(data: JSONObject): ProcessesUi {
    val array = data.getJSONArray("processes")
    require(data.getInt("total") == array.length())
    val rows = List(array.length()) { index ->
        val row = array.getJSONObject(index)
        LiveProcess(
            row.getString("name"), row.getInt("pid").also { require(it > 0) },
            row.getLong("start_ticks").also { require(it >= 0) }.toString(), row.getString("owner"),
            row.optDouble("cpu_percent").takeIf { it.isFinite() && it >= 0 },
            if (row.isNull("rss_bytes")) null else row.getLong("rss_bytes").takeIf { it >= 0 },
            row.optString("state", ""),
        )
    }
    require(rows.distinctBy(LiveProcess::pid).size == rows.size)
    return ProcessesUi(rows, data.getLong("timestamp_ms").also { require(it > 0) }, loading = false)
}

internal fun processStateLabel(state: String): String = when (state) {
    "R" -> "Running"
    "S" -> "Sleeping"
    "I" -> "Idle"
    "T", "t" -> "Stopped"
    "D" -> "Uninterruptible sleep"
    "Z" -> "Zombie"
    "X", "x" -> "Dead"
    "K" -> "Wakekill"
    "W" -> "Waking or paging"
    "P" -> "Parked"
    else -> "Unknown"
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
internal fun LiveProcessesScreen(state: ProcessesUi, modifier: Modifier = Modifier) {
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(ProcessSort.CPU) }
    var descending by rememberSaveable { mutableStateOf(true) }
    val rows = remember(state.rows, query, sort, descending) { processResults(state.rows, query, sort, descending) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        item("title") {
            Text("Processes", style = MaterialTheme.typography.titleLarge)
            if (!state.loading && state.error == null) {
                Text("${rows.size} matching", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item("search") { NexoraSearchBar(query, { query = it }, prompt = "Search name, user or PID") }
        item("sort") {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ProcessSort.entries.forEach { option ->
                    FilterChip(sort == option, {
                        if (sort == option) descending = !descending
                        else {
                            sort = option
                            descending = true
                        }
                    }, label = { Text(option.name + if (sort != option) "" else if (descending) " ↓" else " ↑") })
                }
            }
        }
        val status = state.error ?: when {
            state.loading -> "Collecting processes…"
            rows.isEmpty() -> "No matching processes"
            else -> null
        }
        if (status != null) item("status") { Text(status, style = MaterialTheme.typography.bodySmall) }
        if (state.error == null) {
            items(rows, key = LiveProcess::key) { process ->
                ShadedCard(Modifier.fillMaxWidth().animateItem(
                    fadeInSpec = NexoraMotion.spec(NexoraMotion.Fast), placementSpec = NexoraMotion.placement,
                    fadeOutSpec = NexoraMotion.spec(NexoraMotion.Fast),
                )) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${process.name.ifBlank { "Unavailable" }} · PID ${process.pid}",
                            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val owner = process.owner.ifBlank { "Unavailable" }
                        val cpu = process.cpu?.let { "${formatNumber(it)}%" } ?: "Unavailable"
                        Text("$owner · ${processStateLabel(process.state)} · CPU $cpu · RAM ${formatBytes(process.rss)}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
