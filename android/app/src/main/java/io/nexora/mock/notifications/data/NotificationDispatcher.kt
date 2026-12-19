package io.nexora.mock.notifications.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.nexora.mock.NexoraLinks
import io.nexora.mock.R
import io.nexora.mock.auth.PairedAuthRepository
import java.security.MessageDigest

internal enum class NexoraNotificationChannel(val id: String, val label: String, val description: String, val importance: Int) {
    CRITICAL("critical_alerts", "Critical alerts", "Critical hardware, storage, server and application failures", NotificationManager.IMPORTANCE_HIGH),
    SERVER("server_status", "Server status", "Server power, connectivity and recovery updates", NotificationManager.IMPORTANCE_DEFAULT),
    DEVICE("device_events", "Device alerts", "Device and external drive connection changes", NotificationManager.IMPORTANCE_DEFAULT),
    SERVICES_APPS("services_apps", "Services and applications", "System services, Podman containers and applications", NotificationManager.IMPORTANCE_DEFAULT),
    MAINTENANCE("maintenance", "Maintenance", "Backups, updates and storage maintenance", NotificationManager.IMPORTANCE_LOW),
}

internal fun ServerEvent.notificationChannel(): NexoraNotificationChannel {
    if (severity == NotificationSeverity.CRITICAL) return NexoraNotificationChannel.CRITICAL
    when (type) {
        ServerEventType.RAID_DEGRADED, ServerEventType.STORAGE_USAGE_CRITICAL -> return NexoraNotificationChannel.CRITICAL
        ServerEventType.STORAGE_DISCONNECTED -> return NexoraNotificationChannel.DEVICE
        ServerEventType.APP_INSTALL_COMPLETED -> return NexoraNotificationChannel.MAINTENANCE
        else -> Unit
    }
    return when (category) {
        NotificationCategory.SERVER -> NexoraNotificationChannel.SERVER
        NotificationCategory.DEVICE -> NexoraNotificationChannel.DEVICE
        NotificationCategory.SERVICE, NotificationCategory.PODMAN, NotificationCategory.APP -> NexoraNotificationChannel.SERVICES_APPS
        NotificationCategory.STORAGE, NotificationCategory.BACKUP, NotificationCategory.MAINTENANCE -> NexoraNotificationChannel.MAINTENANCE
    }
}

class NotificationDispatcher(context: Context) : NotificationPublisher {
    private val app = context.applicationContext
    private val auth = PairedAuthRepository.forContext(app)
    private val platform = requireNotNull(app.getSystemService(NotificationManager::class.java))
    private val manager = NotificationManagerCompat.from(app)

    init {
        platform.createNotificationChannels(NexoraNotificationChannel.entries.map { channel ->
            NotificationChannel(channel.id, channel.label, channel.importance).apply {
                description = channel.description
                lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET
            }
        })
    }

    override fun hasAccess(): Boolean = auth.hasCurrentAccess()

    override fun canPost(event: ServerEvent): Boolean {
        if (!hasAccess()) return false
        if (event.demo && app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return false
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val channel = platform.getNotificationChannel(event.notificationChannel().id)
        return granted && manager.areNotificationsEnabled() && channel != null && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun post(event: ServerEvent): NotificationResult = synchronized(deliveryLock) {
        if (!hasAccess()) return@synchronized NotificationResult.AUTH_REQUIRED
        if (!canPost(event)) return@synchronized NotificationResult.BLOCKED
        try {
            val destination = PendingIntent.getActivity(
                app, 0, NexoraLinks.intent(app, "notifications"), PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(app, event.notificationChannel().id)
                .setSmallIcon(R.drawable.ic_server_notification)
                .setContentTitle(app.getString(R.string.widget_nexora))
                .setContentText(app.getString(R.string.notification_open_inbox))
                .setContentIntent(destination)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setWhen(event.timestamp)
                .setShowWhen(true)
                .setOnlyAlertOnce(!event.demo)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationTag(event), notificationId(event), notification)
            NotificationResult.POSTED
        } catch (_: SecurityException) {
            NotificationResult.BLOCKED
        } catch (_: IllegalArgumentException) {
            NotificationResult.FAILED
        }
    }

    override fun isPosted(event: ServerEvent): Boolean = platform.activeNotifications.any {
        it.id == notificationId(event) && it.tag == notificationTag(event) &&
            it.notification.`when` == event.timestamp
    }

    private fun notificationId(event: ServerEvent) = if (event.demo) DEMO_NOTIFICATION_ID else SERVER_EVENT_NOTIFICATION_ID

    private fun notificationTag(event: ServerEvent): String? {
        if (event.demo) return null
        val key = event.ongoingKey ?: event.id
        val kind = if (event.ongoingKey == null) "event" else "ongoing"
        val tag = "$kind:${event.serverId.length}:${event.serverId}:$key"
        return MessageDigest.getInstance("SHA-256").digest(tag.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val DEMO_NOTIFICATION_ID = 7401
        private const val SERVER_EVENT_NOTIFICATION_ID = 7402
        private val deliveryLock = Any()

        internal fun clearDelivered(context: Context) = synchronized(deliveryLock) {
            val platform = requireNotNull(context.getSystemService(NotificationManager::class.java))
            platform.activeNotifications.filter {
                it.id == DEMO_NOTIFICATION_ID || it.id == SERVER_EVENT_NOTIFICATION_ID
            }.forEach { platform.cancel(it.tag, it.id) }
        }
    }
}
