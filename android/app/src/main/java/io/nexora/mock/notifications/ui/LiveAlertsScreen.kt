package io.nexora.mock.notifications.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.notifications.data.AlertTopic
import io.nexora.mock.notifications.data.LiveAlert
import io.nexora.mock.notifications.data.LiveAlertDelivery
import io.nexora.mock.notifications.data.LiveAlertPage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun LiveAlertsScreen(
    page: LiveAlertPage?, error: String?, onBack: () -> Unit, settings: () -> Unit,
    refresh: () -> Unit, action: (String, Long?) -> Unit, open: (LiveAlert) -> Unit,
    isRefreshing: Boolean = false,
) {
    var unreadOnly by rememberSaveable { mutableStateOf(false) }
    var detail by remember { mutableStateOf<LiveAlert?>(null) }
    val zone = ZoneId.systemDefault()
    val now = LocalDate.now(zone)
    val groups = page?.events.orEmpty().filter { !it.dismissed && (!unreadOnly || !it.read) }
        .sortedByDescending(LiveAlert::timestamp).groupBy {
            val day = Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate()
            when (day) {
                now -> "Today"
                now.minusDays(1) -> "Yesterday"
                else -> "Earlier"
            }
        }
    Column(Modifier.fillMaxSize()) {
        NotificationHeader("Notifications", onBack) {
            MotionTextButton(settings) { Text("Settings") }
        }
        NexoraSegments(listOf("All", "Unread"), if (unreadOnly) 1 else 0, { unreadOnly = it == 1 },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        NexoraRefreshBox(isRefreshing, refresh, Modifier.weight(1f)) {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error != null) item {
                    Text(error, style = MaterialTheme.typography.bodyMedium)
                    MotionTextButton(refresh, enabled = !isRefreshing) { Text("Retry") }
                }
                if (page == null && error == null) item { Text("Checking for notifications…") }
                if ((page?.unread ?: 0) > 0) item {
                    MotionTextButton({ action("read_all", null) }) { Text("Mark all as read") }
                }
                if (page != null && groups.isEmpty() && error == null) item {
                    Text(if (unreadOnly) "You’re all caught up." else "No notifications yet.")
                }
                groups.forEach { (day, items) ->
                    item(key = day) { Text(day, style = MaterialTheme.typography.titleMedium) }
                    items(items, key = { it.id }) { event ->
                        ShadedCard(Modifier.fillMaxWidth().clickable {
                            detail = event
                            if (!event.read) action("read", event.id)
                        }) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(event.title, style = MaterialTheme.typography.titleMedium,
                                    color = if (event.severity == "critical") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                                Text(event.description, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                                val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(zone)
                                    .format(Instant.ofEpochMilli(event.timestamp))
                                Text(listOfNotNull(event.topic.label, time, "Unread".takeUnless { event.read }).joinToString(" · "),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
    detail?.let { event ->
        NexoraDialog(
            onDismissRequest = { detail = null },
            title = { Text(event.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(event.description)
                    if (event.actor.isNotBlank()) Text("By ${event.actor}", style = MaterialTheme.typography.bodySmall)
                    if (event.severity != "info" && !event.acknowledged) {
                        MotionTextButton({ detail = null; action("acknowledge", event.id) }) { Text("Acknowledge notification") }
                    }
                    if (event.severity == "info" && !event.active) {
                        MotionTextButton({ detail = null; action("dismiss", event.id) }) { Text("Dismiss") }
                    }
                }
            },
            confirmButton = {
                if (event.destination != "notifications") {
                    MotionTextButton({ detail = null; open(event) }) {
                        Text(if (event.destination == "drive-protection") "View drive" else "Open")
                    }
                }
            },
            dismissButton = { MotionTextButton({ detail = null }) { Text("Close") } },
        )
    }
}

@Composable
internal fun LiveAlertSettings(
    delivery: LiveAlertDelivery, scope: String, back: () -> Unit,
    requestPermission: (() -> Unit)?, onTest: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        NotificationHeader("Notifications", back)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text("Choose which alerts appear on this device. Server history and monitoring continue independently.") }
            if (requestPermission != null) {
                item { MotionTextButton(requestPermission) { Text("Allow Android notifications") } }
            }
            items(AlertTopic.entries, key = { it.wire }) { topic ->
                var enabled by remember(scope, topic) { mutableStateOf(delivery.enabled(scope, topic)) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(topic.label, Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { value ->
                        delivery.setEnabled(scope, topic, value)
                        enabled = value
                    })
                }
            }
            item { MotionTextButton(onTest) { Text("Send test notification") } }
        }
    }
}
