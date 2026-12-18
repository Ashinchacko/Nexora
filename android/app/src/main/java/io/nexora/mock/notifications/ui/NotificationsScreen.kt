package io.nexora.mock.notifications.ui

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSegments
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.motionPress
import io.nexora.mock.design.rememberNexoraHaptics
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.notifications.data.NotificationSeverity
import io.nexora.mock.notifications.data.NotificationState
import io.nexora.mock.notifications.data.ServerEvent
import io.nexora.mock.notifications.data.ServerEventType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date

private enum class HistoryFilter(val label: String) {
    ALL("All"),
    UNREAD("Unread"),
    IMPORTANT("Important"),
}

@Composable
internal fun NotificationsScreen(
    state: NotificationState,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onMarkRead: (String) -> Unit,
    onMarkAllRead: () -> Unit,
    onClearHistory: () -> Unit,
    onOpen: (ServerEvent) -> Unit
) {
    var filter by rememberSaveable { mutableStateOf(HistoryFilter.ALL) }
    var more by remember { mutableStateOf(false) }
    var clearConfirmation by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val haptic = rememberNexoraHaptics()
    val unreadCount = state.history.count { !it.read }
    val zone = ZoneId.systemDefault()
    val groups = remember(state.history, filter, zone) {
        state.history.filter { event ->
            when (filter) {
                HistoryFilter.ALL -> true
                HistoryFilter.UNREAD -> !event.read
                HistoryFilter.IMPORTANT -> event.severity == NotificationSeverity.CRITICAL ||
                    event.severity == NotificationSeverity.HIGH
            }
        }.sortedByDescending(ServerEvent::timestamp)
            .groupBy { Instant.ofEpochMilli(it.timestamp).atZone(zone).toLocalDate() }
    }

    Column(Modifier.fillMaxSize()) {
        NotificationHeader("Notifications", onBack) {
            Box {
                MotionIconButton(onClick = { more = true }) {
                    Icon(painterResource(R.drawable.ic_more), "Manage notifications", Modifier.size(22.dp))
                }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text("Notification Settings") }, onClick = {
                        more = false
                        onSettings()
                    })
                    DropdownMenuItem(text = { Text("Clear history") }, enabled = state.history.isNotEmpty(), onClick = {
                        more = false
                        clearConfirmation = true
                    })
                }
            }
        }
        NexoraSegments(
            labels = HistoryFilter.entries.map { choice ->
                if (choice == HistoryFilter.UNREAD && unreadCount > 0) {
                    "${choice.label} ($unreadCount)"
                } else {
                    choice.label
                }
            },
            selectedIndex = filter.ordinal,
            onSelect = { filter = HistoryFilter.entries[it] },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                groups.forEach { (day, events) ->
                    item(key = "date-$day") {
                        NotificationSection(dateHeading(day, zone), Modifier.animateItem(placementSpec = NexoraMotion.placement))
                    }
                    items(events, key = { "event-${it.id}" }) { event ->
                        HistoryCard(
                            event, Modifier.animateItem(placementSpec = NexoraMotion.placement),
                            onClick = { selectedId = event.id },
                        )
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = groups.isEmpty(),
                modifier = Modifier.align(Alignment.Center),
                enter = fadeIn(NexoraMotion.spec()),
                exit = fadeOut(NexoraMotion.spec(NexoraMotion.Fast)),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_notification_bell), null,
                        Modifier.size(44.dp).padding(bottom = 8.dp), tint = MaterialTheme.colorScheme.primary,
                    )
                    Text("You're all caught up", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
        }
        AnimatedVisibility(
            visible = unreadCount > 0,
            enter = expandVertically(animationSpec = NexoraMotion.spec()) + fadeIn(NexoraMotion.spec()),
            exit = shrinkVertically(animationSpec = NexoraMotion.spec()) + fadeOut(NexoraMotion.spec(NexoraMotion.Fast)),
        ) {
            PrimaryButton(
                onClick = { onMarkAllRead(); haptic(HapticFeedbackType.Confirm) },
                enabled = unreadCount > 0,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 48.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(R.drawable.ic_check), null, Modifier.size(20.dp))
                    Text("Mark all as read")
                }
            }
        }
    }

    state.history.firstOrNull { it.id == selectedId }?.let { event ->
        NexoraDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(event.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(event.message)
                    Text(
                        "${event.category.label} · ${event.severity.label}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (event.demo) EventTag("Demo notification")
                }
            },
            confirmButton = {
                MotionTextButton(onClick = {
                    selectedId = null
                    if (!event.read) onMarkRead(event.id)
                    onOpen(event)
                }) { Text(event.actionLabel) }
            },
            dismissButton = {
                MotionTextButton(onClick = {
                    if (!event.read) onMarkRead(event.id)
                    selectedId = null
                }) { Text(if (event.read) "Close" else "Mark as read") }
            }
        )
    }

    if (clearConfirmation) {
        NexoraDialog(
            onDismissRequest = { clearConfirmation = false },
            title = { Text("Clear notification history?") },
            text = { Text("All saved notifications will be removed from Nexora.") },
            confirmButton = {
                MotionTextButton(onClick = {
                    clearConfirmation = false
                    selectedId = null
                    onClearHistory()
                }) { Text("Clear history", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                MotionTextButton(onClick = { clearConfirmation = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun HistoryCard(event: ServerEvent, modifier: Modifier, onClick: () -> Unit) {
    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(event.timestamp))
    val interactionSource = remember { MutableInteractionSource() }
    NotificationPanel(modifier.motionPress(interactionSource), highlighted = !event.read) {
        Row(
            Modifier.fillMaxWidth().clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                role = Role.Button,
                onClickLabel = "View notification",
                onClick = onClick,
            )
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                NotificationEventSummary(event, time)
                Text(
                    if (event.read) "${event.severity.label} · Read" else "${event.severity.label} · Unread",
                    modifier = Modifier.padding(start = 48.dp),
                    color = if (event.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium
                )
            }
            ForwardChevron()
        }
    }
}

@Composable
internal fun NotificationEventSummary(event: ServerEvent, time: String? = null) {
    val icon = when {
        event.type == ServerEventType.BACKUP_COMPLETED -> R.drawable.ic_check
        event.severity != NotificationSeverity.INFO -> R.drawable.ic_attention
        else -> event.category.drawable
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(event.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (time != null) {
                    Text(time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                if (event.demo) "${event.serverName} · Demo notification" else event.serverName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                event.message.removePrefix("${event.serverName} — "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EventTag(text: String) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 9.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
    }
}

private fun dateHeading(date: LocalDate, zone: ZoneId): String {
    val today = LocalDate.now(zone)
    return when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    }
}
