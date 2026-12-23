package io.nexora.mock.notifications.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nexora.mock.NexoraLinks
import io.nexora.mock.R
import io.nexora.mock.auth.PairedAuthRepository
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class AlertTopic(val wire: String, val label: String, val channel: String) {
    APPS("apps", "Application activity", "nexora_apps"),
    APP_UPDATES("app_updates", "Application updates", "nexora_apps"),
    UPDATES("system_updates", "System updates", "nexora_system"),
    HEALTH("health", "Server health", "nexora_system"),
    STORAGE("storage", "Storage warnings", "nexora_storage"),
    SECURITY("security", "Security alerts", "nexora_security"),
    BACKUP("backup", "Backup results", "nexora_backup"),
    SYSTEM("system", "System activity", "nexora_system"),
    FILES("files", "File operations", "nexora_system");
}

internal data class LiveAlert(
    val id: Long, val title: String, val description: String, val timestamp: Long,
    val topic: AlertTopic, val severity: String, val route: String, val resource: String,
    val actor: String, val read: Boolean, val acknowledged: Boolean, val active: Boolean, val dismissed: Boolean,
) {
    val destination get() = when (route) {
        "Storage" -> "storage"
        "Drive Protection" -> "drive-protection"
        "Services" -> "services"
        "Apps" -> if (topic == AlertTopic.APP_UPDATES) "app-updates" else "apps"
        "Updates" -> "updates"
        "Backup" -> "backup"
        "Certificates" -> "certificates"
        "Administration" -> "administration"
        "Files" -> "files"
        else -> "notifications"
    }
}

internal data class LiveAlertPage(val events: List<LiveAlert>, val unread: Int, val cursor: Long, val more: Boolean) {
    companion object {
        fun parse(json: JSONObject): LiveAlertPage {
            val items = json.optJSONArray("events")
            val events = (0 until minOf(items?.length() ?: 0, 100)).mapNotNull { index ->
                val event = items?.optJSONObject(index) ?: return@mapNotNull null
                val id = event.optLong("id")
                val timestamp = event.optLong("timestamp_ms")
                val title = event.optString("title").take(120)
                val topic = AlertTopic.entries.firstOrNull { it.wire == event.optString("category") }
                    ?: return@mapNotNull null
                if (id <= 0 || timestamp !in 1..253_402_300_799_000L || title.isBlank()) return@mapNotNull null
                LiveAlert(id, title, event.optString("description").take(400), timestamp, topic,
                    event.optString("severity"), event.optString("route"), event.optString("resource").take(160),
                    event.optString("actor").take(80), event.optBoolean("read"), event.optBoolean("acknowledged"),
                    event.optBoolean("active"), event.optBoolean("dismissed"))
            }
            return LiveAlertPage(events, json.optInt("unread").coerceAtLeast(0), json.optLong("next_cursor"), json.optBoolean("more"))
        }
    }
}

internal class LiveAlertDelivery(context: Context) {
    private val app = context.applicationContext
    private val settings = app.getSharedPreferences("nexora_live_alert_delivery", Context.MODE_PRIVATE)
    private val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))

    fun enabled(scope: String, topic: AlertTopic) = settings.getBoolean("$scope:${topic.wire}", true)
    fun setEnabled(scope: String, topic: AlertTopic, enabled: Boolean) =
        settings.edit().putBoolean("$scope:${topic.wire}", enabled).apply()

    fun cursor(scope: String) = settings.getLong("$scope:cursor", 0L).takeIf { it > 0 }

    fun observe(scope: String, page: LiveAlertPage) = synchronized(deliveryLock) {
        page.events.forEach { event ->
            val tag = "$scope:event:${event.id}"
            if (event.read || event.dismissed) {
                manager.cancel(tag, 7402)
                return@forEach
            }
            val receipt = "$tag:${event.timestamp}:${event.severity}"
            if (!settings.contains(receipt) && enabled(scope, event.topic) &&
                post(event.title, event.description, event.topic.channel, event.severity, tag,
                    event.destination, event.resource.takeIf { event.destination == "drive-protection" })) {
                settings.edit().putLong(receipt, System.currentTimeMillis()).commit()
            }
        }
        val oldCursor = cursor(scope) ?: 0L
        if (page.cursor > oldCursor) settings.edit().putLong("$scope:cursor", page.cursor).apply()
        val stale = settings.all.filter { (key, value) ->
            key.startsWith("$scope:event:") && value is Long && value < System.currentTimeMillis() - 30L * 86_400_000
        }
        if (stale.isNotEmpty()) settings.edit().also { edit -> stale.keys.forEach(edit::remove) }.apply()
    }

    fun test(): Boolean = post("Nexora test notification", "Notifications are enabled on this device.",
        "nexora_system", "info", "test", "notifications")

    @android.annotation.SuppressLint("MissingPermission")
    private fun post(title: String, detail: String, category: String, severity: String, tag: String,
                     destination: String, resource: String? = null): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val compat = NotificationManagerCompat.from(app)
        if (!compat.areNotificationsEnabled()) return false
        val channels = listOf(
            Triple("critical_alerts", "Critical alerts", NotificationManager.IMPORTANCE_HIGH),
            Triple("nexora_storage", "Storage and hardware", NotificationManager.IMPORTANCE_DEFAULT),
            Triple("nexora_apps", "Applications and updates", NotificationManager.IMPORTANCE_LOW),
            Triple("nexora_system", "System activity", NotificationManager.IMPORTANCE_LOW),
            Triple("nexora_security", "Security", NotificationManager.IMPORTANCE_DEFAULT),
            Triple("nexora_backup", "Backups", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannels(channels.map { (id, label, importance) ->
            NotificationChannel(id, label, importance).apply { lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET }
        })
        val channel = if (severity == "critical") "critical_alerts" else category
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val target = PendingIntent.getActivity(app, 0, NexoraLinks.intent(app, destination, resource),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_server_notification)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(target)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
        return try {
            compat.notify(tag, 7402, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    companion object {
        private val deliveryLock = Any()
    }
}

class LiveNotificationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val auth = PairedAuthRepository.forContext(applicationContext)
        val delivery = LiveAlertDelivery(applicationContext)
        return try {
            repeat(5) {
                val (scope, response) = auth.backgroundNotifications(cursorFor = delivery::cursor) ?: return Result.success()
                val page = LiveAlertPage.parse(response)
                delivery.observe(scope, page)
                if (!page.more) return Result.success()
            }
            Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        internal fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LiveNotificationWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "nexora-live-alert-delivery", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
