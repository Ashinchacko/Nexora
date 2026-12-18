package io.nexora.mock.notifications.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.shadedSurface
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import io.nexora.mock.notifications.data.NotificationCategory
import io.nexora.mock.notifications.data.NotificationState
import io.nexora.mock.notifications.data.ServerEvent

@Composable
internal fun NotificationPermissionScreen(onEnable: () -> Unit, onNotNow: () -> Unit) {
    BackHandler(onBack = onNotNow)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ShadedCard(
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    BellHeader(
                        "Stay informed about your server",
                        "Nexora can notify you about disk failures, server shutdowns and important system events."
                    )
                    NotificationPanel {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            ExplanationRow("Disk and RAID issues", R.drawable.ic_storage)
                            ExplanationRow("Server status changes", R.drawable.ic_overview)
                            ExplanationRow("Device disconnections", R.drawable.ic_apps_network)
                            ExplanationRow("Service and application failures", R.drawable.ic_services)
                        }
                    }
                    PrimaryButton(onClick = onEnable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Enable notifications")
                    }
                    MotionOutlinedButton(onClick = onNotNow, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Not now")
                    }
                }
            }
        }
    }
}

@Composable
internal fun NotificationSettingsScreen(
    state: NotificationState,
    onBack: () -> Unit,
    onMasterChanged: (Boolean) -> Unit,
    onCategoryChanged: (NotificationCategory, Boolean) -> Unit,
    onAndroidSettings: () -> Unit,
    onEnablePermission: (() -> Unit)? = null,
    onTest: (() -> Unit)? = null
) {
    Column(Modifier.fillMaxSize()) {
        NotificationHeader("Notification Settings", onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            NotificationPanel {
                AlertSwitch("Enable server notifications", R.drawable.ic_notification_bell, state.enabled, onMasterChanged)
            }
            NotificationSection("Alert types")
            NotificationPanel {
                Column {
                    NotificationCategory.entries.forEachIndexed { index, category ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        AlertSwitch(
                            category.settingLabel,
                            category.drawable,
                            state.isCategoryEnabled(category),
                            { onCategoryChanged(category, it) }
                        )
                    }
                }
            }
            NotificationSection("Other")
            if (onEnablePermission != null) {
                MotionOutlinedButton(onClick = onEnablePermission, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Enable notifications")
                }
            }
            NotificationPanel {
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onAndroidSettings)
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    DashIcon(DashGlyph.Logs, MaterialTheme.colorScheme.primary, Modifier.size(22.dp))
                    Text("Open Android notification settings", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    ForwardChevron()
                }
            }
            if (onTest != null) {
                MotionOutlinedButton(onClick = onTest, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Test notification")
                }
            }
        }
    }
}

@Composable
internal fun TestNotificationScreen(
    preview: ServerEvent,
    demoSent: Boolean,
    onBack: () -> Unit,
    onSend: () -> Unit,
    onReset: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        NotificationHeader("Test Notification", onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BellHeader(
                "Send a test notification",
                "Send a single demo notification to verify permissions and notification setup."
            )
            NotificationPanel {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    NotificationEventSummary(preview)
                    Text(
                        preview.actionLabel,
                        Modifier.padding(start = 48.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            PrimaryButton(
                onClick = onSend,
                enabled = !demoSent,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text("Send test notification")
            }
            MotionOutlinedButton(
                onClick = onReset,
                enabled = demoSent,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text("Reset Test State")
            }
        }
    }
}

@Composable
internal fun NotificationHeader(
    title: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {}
) {
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MotionIconButton(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "Back" }
        ) {
            DashIcon(
                DashGlyph.Arrow, MaterialTheme.colorScheme.onSurface,
                Modifier.size(24.dp).rotate(if (isLtr) 180f else 0f)
            )
        }
        Text(
            title, Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
        )
        actions()
    }
}

@Composable
internal fun ForwardChevron() {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    DashIcon(
        DashGlyph.Arrow,
        MaterialTheme.colorScheme.onSurfaceVariant,
        Modifier.size(18.dp).rotate(if (isRtl) 180f else 0f)
    )
}

@Composable
internal fun NotificationPanel(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    content: @Composable () -> Unit
) {
    ShadedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = if (highlighted) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
    ) { content() }
}

@Composable
internal fun NotificationSection(label: String, modifier: Modifier = Modifier) {
    Text(
        label,
        modifier.padding(start = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold
    )
}

@Composable
private fun BellHeader(title: String, detail: String) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            Modifier.size(72.dp).shadedSurface(RoundedCornerShape(18.dp), elevated = true),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painterResource(R.drawable.ic_notification_bell), null, Modifier.size(42.dp),
                tint = colors.onSecondaryContainer
            )
        }
        Text(
            title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant, textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ExplanationRow(label: String, icon: Int) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun AlertSwitch(label: String, icon: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(painterResource(icon), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = null)
    }
}

internal val NotificationCategory.drawable: Int
    get() = when (this) {
        NotificationCategory.STORAGE -> R.drawable.ic_storage
        NotificationCategory.SERVER -> R.drawable.ic_overview
        NotificationCategory.DEVICE -> R.drawable.ic_apps_network
        NotificationCategory.SERVICE -> R.drawable.ic_services
        NotificationCategory.PODMAN -> R.drawable.ic_apps_container
        NotificationCategory.BACKUP -> R.drawable.ic_apps_image
        NotificationCategory.APP -> R.drawable.ic_apps_pod
        NotificationCategory.MAINTENANCE -> R.drawable.ic_check
    }
