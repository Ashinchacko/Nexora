package io.nexora.mock.system

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.*
import io.nexora.mock.design.*

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SystemScreen(snapshot: Snapshot, page: SystemPage, onPage: (SystemPage) -> Unit,
    screen: ProfileScreenState, onServices: (ServiceQuery) -> Unit, onMounts: (String) -> Unit, modifier: Modifier) {
    Column(modifier) {
        SecondaryScrollableTabRow(selectedTabIndex = page.ordinal, edgePadding = 12.dp) {
            SystemPage.entries.forEach { item -> Tab(selected = page == item, onClick = { onPage(item) }, text = { Text(item.name) }) }
        }
        val query = screen.services
        val services = queryServices(snapshot.services, query)
        val mounts = snapshot.filesystems.filter { it.mountPath.contains(screen.mountSearch, true) || it.filesystemType.contains(screen.mountSearch, true) }
        LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                SectionTitle(if (page == SystemPage.Services) "System services" else "Mounted filesystems")
                MetricLabel("Bundled snapshot · read-only · not live")
            }
            if (page == SystemPage.Services) {
                item {
                    Text(if (snapshot.services.isEmpty()) "Service readings unavailable" else
                        "${snapshot.services.size} units · ${services.size} shown")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Running", "Failed", "Stopped", "Unavailable").forEach { status ->
                            StatusLabel("$status: ${snapshot.services.count { it.status == status }}", status)
                        }
                    }
                }
                item { OutlinedTextField(query.text, { onServices(query.copy(text = it)) }, label = { Text("Search name or description") }, modifier = Modifier.fillMaxWidth()) }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(null, "Running", "Failed", "Stopped", "Unavailable").forEach { status ->
                            FilterChip(selected = query.status == status, onClick = { onServices(query.copy(status = status)) }, label = { Text(status ?: "All") }, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ServiceSort.entries.forEach { sort ->
                            FilterChip(selected = query.sort == sort, onClick = { onServices(query.copy(sort = sort)) }, label = { Text("Sort: ${sort.name}") }, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                }
                if (services.isEmpty()) item { Text("No services match. Change the search or status filter.") }
                items(services, key = { "service-${it.name}" }) { service ->
                    ShadedCard(Modifier.animateItem(placementSpec = NexoraMotion.placement).fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(service.name, style = MaterialTheme.typography.titleMedium)
                            Text(service.description)
                            StatusLabel(service.status, service.status)
                        }
                    }
                }
            } else {
                item { Text("Mounts are not physical disks. Capacities can overlap and are not added together. Free space and usage are independent readings.") }
                item { OutlinedTextField(screen.mountSearch, onMounts, label = { Text("Search mount path or filesystem") }, modifier = Modifier.fillMaxWidth()) }
                item { Text("${mounts.size} of ${snapshot.filesystems.size} mounts shown") }
                if (mounts.isEmpty()) item { Text("No mounts match, or filesystem readings are unavailable.") }
                items(mounts, key = { "mount-${it.mountPath}" }) { mount ->
                    MountCard(mount, Modifier.animateItem(placementSpec = NexoraMotion.placement))
                }
            }
        }
    }
}

@Composable
private fun StatusLabel(label: String, status: String) {
    val color = when (status) {
        "Running" -> MaterialTheme.colorScheme.primary
        "Failed" -> attentionColor(critical = true)
        "Stopped" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text("${when (status) { "Running" -> "✓"; "Failed" -> "!"; "Stopped" -> "–"; else -> "?" }} $label",
        color = color, modifier = Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
}
