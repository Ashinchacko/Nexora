package io.nexora.mock.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import io.nexora.mock.NexoraLinks
import io.nexora.mock.R
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.PairedAuthRepository

internal object ServerStatusWidget : NexoraWidget(WidgetKind.ServerStatus)
internal object ResourceUsageWidget : NexoraWidget(WidgetKind.ResourceUsage)
internal object StorageRaidWidget : NexoraWidget(WidgetKind.StorageRaid)
internal object SystemHealthWidget : NexoraWidget(WidgetKind.SystemHealth)
internal object NetworkUsageWidget : NexoraWidget(WidgetKind.NetworkUsage)

abstract class NexoraWidgetReceiver : GlanceAppWidgetReceiver() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        WidgetRefresh.widgetsChanged(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        appWidgetIds.forEach { WidgetRefresh.widgetRemoved(context, it) }
        WidgetRefresh.widgetsChanged(context)
    }
}

class ServerStatusWidgetReceiver : NexoraWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ServerStatusWidget
}

class ResourceUsageWidgetReceiver : NexoraWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ResourceUsageWidget
}

class StorageRaidWidgetReceiver : NexoraWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = StorageRaidWidget
}

class SystemHealthWidgetReceiver : NexoraWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SystemHealthWidget
}

class NetworkUsageWidgetReceiver : NexoraWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NetworkUsageWidget
}

internal fun widgetFor(kind: WidgetKind): GlanceAppWidget = when (kind) {
    WidgetKind.ServerStatus -> ServerStatusWidget
    WidgetKind.ResourceUsage -> ResourceUsageWidget
    WidgetKind.StorageRaid -> StorageRaidWidget
    WidgetKind.SystemHealth -> SystemHealthWidget
    WidgetKind.NetworkUsage -> NetworkUsageWidget
}

internal fun widgetKindFor(receiverClassName: String): WidgetKind? = when (receiverClassName) {
    ServerStatusWidgetReceiver::class.java.name -> WidgetKind.ServerStatus
    ResourceUsageWidgetReceiver::class.java.name -> WidgetKind.ResourceUsage
    StorageRaidWidgetReceiver::class.java.name -> WidgetKind.StorageRaid
    SystemHealthWidgetReceiver::class.java.name -> WidgetKind.SystemHealth
    NetworkUsageWidgetReceiver::class.java.name -> WidgetKind.NetworkUsage
    else -> null
}

@get:StringRes
internal val WidgetKind.title: Int
    get() = when (this) {
        WidgetKind.ServerStatus -> R.string.widget_server_status
        WidgetKind.ResourceUsage -> R.string.widget_resource_usage
        WidgetKind.StorageRaid -> R.string.widget_storage_raid
        WidgetKind.SystemHealth -> R.string.widget_system_health
        WidgetKind.NetworkUsage -> R.string.widget_network_usage
    }

internal val WidgetKind.hasInterface: Boolean
    get() = this == WidgetKind.NetworkUsage || this == WidgetKind.ResourceUsage

internal abstract class NexoraWidget(private val kind: WidgetKind) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val store = WidgetStore(context)
        val auth = PairedAuthRepository.forContext(context)
        val access = auth.state.value
        if (access is AuthState.SignedIn) {
            WidgetRefresh.scheduleAccessExpiry(context, access.session.expiresAt)
            WidgetRefresh.initialSnapshot(context)
        }
        provideContent {
            val accessState by auth.state.collectAsState()
            if (accessState is AuthState.SignedIn && auth.hasCurrentAccess()) {
                val revision by WidgetStore.changes.collectAsState()
                val config = remember(revision) { store.readConfig(appWidgetId) }
                val snapshot = remember(revision) { store.readSnapshot() }
                val stale = snapshot != null &&
                    System.currentTimeMillis() - snapshot.updatedAtMillis >= config.refreshMinutes * 120_000L
                WidgetContent(kind, appWidgetId, snapshot, config, stale)
            } else {
                LockedWidgetContent(kind)
            }
        }
    }
}

internal fun widgetSignInIntent(context: Context): PendingIntent = PendingIntent.getActivity(
    context, 0, NexoraLinks.intent(context, "home"), PendingIntent.FLAG_IMMUTABLE,
)

@Composable
private fun LockedWidgetContent(kind: WidgetKind) {
    val context = LocalContext.current
    val size = LocalSize.current
    val layout = widgetLayout(size.width, size.height)
    val palette = widgetPalette(context, WidgetTheme.Dark)
    Column(
        modifier = GlanceModifier.fillMaxSize()
            .background(ImageProvider(palette.background), ContentScale.FillBounds)
            .appWidgetBackground()
            .cornerRadius(20.dp)
            .clickable(actionStartActivity(NexoraLinks.intent(context, "home")))
            .padding(horizontal = layout.horizontalPadding, vertical = layout.verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WidgetText(context.getString(kind.title), palette.text, size = layout.title, emphasized = true)
        Spacer(GlanceModifier.height(layout.gap))
        WidgetText(context.getString(R.string.widget_sign_in), palette.secondary, maxLines = 2)
    }
}

@Composable
private fun WidgetContent(kind: WidgetKind, appWidgetId: Int, snapshot: WidgetSnapshot?, config: WidgetConfig, stale: Boolean) {
    val context = LocalContext.current
    val size = LocalSize.current
    val layout = widgetLayout(size.width, size.height)
    val palette = widgetPalette(context, config.theme)
    val destination = when (kind) {
        WidgetKind.ServerStatus -> "home"
        WidgetKind.ResourceUsage -> config.metrics.firstOrNull { it != WidgetMetric.Network }
            ?.let { if (it == WidgetMetric.Cpu) "cpu" else "ram" } ?: "network"
        WidgetKind.StorageRaid -> "storage"
        WidgetKind.SystemHealth -> "services"
        WidgetKind.NetworkUsage -> "network"
    }
    val resources = context.resources
    val widgetLink = if (destination == "network") "widget-instance:$appWidgetId" else null
    CompositionLocalProvider(LocalWidgetLayout provides layout) {
        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(ImageProvider(palette.background), ContentScale.FillBounds)
                .appWidgetBackground()
                .cornerRadius(20.dp)
                .clickable(actionStartActivity(NexoraLinks.intent(context, destination, widgetLink)))
                .padding(horizontal = layout.horizontalPadding, vertical = if (size.height < 80.dp) 4.dp else layout.verticalPadding),
        ) {
            val status = if (stale) WidgetServerStatus.Stale else snapshot?.status ?: WidgetServerStatus.Unknown
            if (kind == WidgetKind.ServerStatus) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    WidgetIcon(R.drawable.ic_widget_server, palette.accent, layout.glyph)
                    Spacer(GlanceModifier.width(layout.gap))
                    WidgetText(resources.getString(R.string.widget_nexora), palette.text, size = layout.title, emphasized = true)
                }
            } else {
                WidgetHeading(resources.getString(kind.title), status, palette)
            }
            Spacer(GlanceModifier.height(if (size.height < 80.dp) 2.dp else layout.gap))
            Column(GlanceModifier.defaultWeight().fillMaxWidth()) {
                if (snapshot == null) {
                    WidgetText(resources.getString(R.string.widget_open_nexora), palette.secondary, maxLines = 2)
                    if (kind == WidgetKind.ServerStatus) WidgetBadge(status, palette)
                } else {
                    when (kind) {
                        WidgetKind.ServerStatus -> ServerStatusContent(snapshot, status, palette)
                        WidgetKind.ResourceUsage -> ResourceUsageContent(snapshot, config, palette)
                        WidgetKind.StorageRaid -> StorageRaidContent(snapshot, config, palette)
                        WidgetKind.SystemHealth -> SystemHealthContent(snapshot, palette)
                        WidgetKind.NetworkUsage -> NetworkUsageContent(snapshot, config, palette)
                    }
                }
            }
        }
    }
}

private fun widgetPalette(context: Context, theme: WidgetTheme): WidgetPalette {
    val light = when (theme) {
        WidgetTheme.Light -> true
        WidgetTheme.Dark -> false
        WidgetTheme.System ->
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_NO
    }
    return if (light) {
        WidgetPalette(
            background = R.drawable.widget_background_light,
            text = Color(0xFF171717),
            secondary = Color(0xFF525252),
            accent = Color(0xFF252525),
            alternateSeries = Color(0xFF626262),
            guide = Color(0xFFB9B9B9),
            chartFill = Color(0xFF535353),
        )
    } else {
        WidgetPalette(
            background = R.drawable.widget_background_dark,
            text = Color(0xFFF7F7F7),
            secondary = Color(0xFFBBBBBB),
            accent = Color(0xFFEEEEEE),
            alternateSeries = Color(0xFFB5B5B5),
            guide = Color(0xFF535353),
            chartFill = Color(0xFFB5B5B5),
        )
    }
}

internal data class WidgetPalette(
    val background: Int,
    val text: Color,
    val secondary: Color,
    val accent: Color,
    val alternateSeries: Color,
    val guide: Color,
    val chartFill: Color,
)
