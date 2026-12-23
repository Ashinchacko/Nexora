package io.nexora.mock

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.nexora.mock.notifications.data.NotificationDestination
import io.nexora.mock.notifications.data.ServerEvent

internal data class NexoraLink(
    val destination: String,
    val resourceId: String?,
    val eventId: String?,
    val profileId: String?
)

internal object NexoraLinks {
    private const val ACTION = "io.nexora.mock.OPEN_DESTINATION"
    private val destinations = setOf("home", "cpu", "ram", "network", "storage", "raid", "services",
        "service", "podman", "apps", "app-updates", "devices", "updates", "backup", "certificates", "notifications", "logs", "drive-protection", "administration", "files")
    private val resourcePattern = Regex("[A-Za-z0-9_.:@-]{1,160}")

    fun intent(context: Context, destination: String, resourceId: String? = null): Intent =
        intent(context, NexoraLink(destination, resourceId, null, null))

    fun eventLink(event: ServerEvent): NexoraLink = NexoraLink(
        when (event.destination) {
            NotificationDestination.HOME -> "home"
            NotificationDestination.STORAGE -> "storage"
            NotificationDestination.RAID -> "raid"
            NotificationDestination.SERVICES -> "services"
            NotificationDestination.SERVICE -> "service"
            NotificationDestination.PODMAN -> "podman"
            NotificationDestination.APPS -> "apps"
            NotificationDestination.DEVICES -> "devices"
            NotificationDestination.UPDATES -> "updates"
            NotificationDestination.APP_UPDATES -> "app-updates"
            NotificationDestination.BACKUP -> "backup"
            NotificationDestination.CERTIFICATES -> "certificates"
            NotificationDestination.NOTIFICATION_HISTORY -> "notifications"
            NotificationDestination.SYSTEM_LOGS -> "logs"
            NotificationDestination.DRIVE_PROTECTION -> "drive-protection"
        },
        event.resourceId?.takeIf { !event.demo && resourcePattern.matches(it) }, event.id, event.serverId
    )

    fun read(intent: Intent?): NexoraLink? {
        if (intent?.action != ACTION) return null
        val uri = intent.data ?: return null
        val destination = uri.pathSegments.singleOrNull()?.takeIf { it in destinations } ?: return null
        if (uri.scheme != "nexora" || uri.authority != "open") return null
        return NexoraLink(
            destination, uri.getQueryParameter("resource")?.takeIf(resourcePattern::matches),
            uri.getQueryParameter("event")?.takeIf { it.length in 1..256 },
            uri.getQueryParameter("profile")?.takeIf { it.length in 1..160 }
        )
    }

    private fun intent(context: Context, link: NexoraLink): Intent {
        val data = Uri.Builder().scheme("nexora").authority("open").appendPath(link.destination).apply {
            link.resourceId?.let { appendQueryParameter("resource", it) }
            link.eventId?.let { appendQueryParameter("event", it) }
            link.profileId?.let { appendQueryParameter("profile", it) }
        }.build()
        return Intent(context, MainActivity::class.java).setAction(ACTION).setData(data)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
