package io.nexora.mock.notifications.data

enum class NotificationCategory(val label: String, val settingLabel: String) {
    STORAGE("Storage", "Disk and storage alerts"),
    SERVER("Server", "Server status alerts"),
    DEVICE("Device", "Device connection alerts"),
    SERVICE("Services", "Service failure alerts"),
    PODMAN("Podman", "Podman container alerts"),
    BACKUP("Backup", "Backup alerts"),
    APP("Applications", "Application alerts"),
    MAINTENANCE("Maintenance", "Updates and maintenance"),
}

enum class NotificationSeverity(val label: String) {
    CRITICAL("Critical"), HIGH("High"), WARNING("Warning"), INFO("Information"),
}

enum class NotificationDestination(val actionLabel: String) {
    HOME("View server"), STORAGE("View storage"), RAID("View RAID"), SERVICES("View services"),
    SERVICE("View service"), PODMAN("View containers"), APPS("View apps"), DEVICES("View devices"),
    UPDATES("View updates"), APP_UPDATES("View updates"), BACKUP("View backups"), CERTIFICATES("View certificates"),
    NOTIFICATION_HISTORY("View history"), SYSTEM_LOGS("View logs"), DRIVE_PROTECTION("View drive"),
}

enum class ServerEventSource { DEMO, ARCH_AGENT, INDEPENDENT_MONITOR }

data class ServerEvent(
    val id: String,
    val serverId: String,
    val serverName: String,
    val type: ServerEventType,
    val message: String,
    val timestamp: Long,
    val resourceId: String? = null,
    val ongoingKey: String? = null,
    val source: ServerEventSource = ServerEventSource.ARCH_AGENT,
    val read: Boolean = false,
) {
    val demo get() = source == ServerEventSource.DEMO
    val category get() = type.category
    val severity get() = type.severity
    val title get() = type.title
    val destination get() = type.destination
    val actionLabel get() = destination.actionLabel
}

typealias NotificationEvent = ServerEvent

enum class ServerEventType(
    val category: NotificationCategory,
    val severity: NotificationSeverity,
    val destination: NotificationDestination,
    val title: String,
) {
    DISK_FAILURE(NotificationCategory.STORAGE, NotificationSeverity.CRITICAL, NotificationDestination.STORAGE, "Disk failure detected"),
    SMART_WARNING(NotificationCategory.STORAGE, NotificationSeverity.WARNING, NotificationDestination.STORAGE, "SMART warning"),
    RAID_DEGRADED(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.RAID, "RAID array degraded"),
    RAID_FAILED(NotificationCategory.STORAGE, NotificationSeverity.CRITICAL, NotificationDestination.RAID, "RAID array failed"),
    RAID_REBUILD_STARTED(NotificationCategory.STORAGE, NotificationSeverity.INFO, NotificationDestination.RAID, "RAID rebuild started"),
    RAID_REBUILD_COMPLETED(NotificationCategory.STORAGE, NotificationSeverity.INFO, NotificationDestination.RAID, "RAID rebuild completed"),
    STORAGE_USAGE_CRITICAL(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.STORAGE, "Critical storage usage"),
    DRIVE_PROTECTION_CRITICAL(NotificationCategory.STORAGE, NotificationSeverity.CRITICAL, NotificationDestination.DRIVE_PROTECTION, "Critical drive failure"),
    DRIVE_PROTECTION_MEDIUM(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.DRIVE_PROTECTION, "Drive needs attention"),
    DRIVE_PROTECTION_LOW(NotificationCategory.STORAGE, NotificationSeverity.WARNING, NotificationDestination.DRIVE_PROTECTION, "Drive health warning"),
    STORAGE_DISCONNECTED(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.STORAGE, "Unexpected storage disconnect"),
    STORAGE_DRIVE_DETECTED(NotificationCategory.STORAGE, NotificationSeverity.INFO, NotificationDestination.STORAGE, "New physical drive detected"),
    STORAGE_PROVISIONED(NotificationCategory.STORAGE, NotificationSeverity.INFO, NotificationDestination.STORAGE, "Storage initialization completed"),
    STORAGE_PROVISION_FAILED(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.STORAGE, "Storage initialization needs attention"),
    STORAGE_SCRUB_COMPLETED(NotificationCategory.STORAGE, NotificationSeverity.INFO, NotificationDestination.RAID, "Btrfs scrub completed"),
    STORAGE_SCRUB_ERRORS(NotificationCategory.STORAGE, NotificationSeverity.HIGH, NotificationDestination.RAID, "Btrfs scrub found errors"),
    SERVER_SHUTDOWN_REQUESTED(NotificationCategory.SERVER, NotificationSeverity.INFO, NotificationDestination.HOME, "Shutdown requested"),
    SERVER_RESTART_REQUESTED(NotificationCategory.SERVER, NotificationSeverity.INFO, NotificationDestination.HOME, "Restart requested"),
    SERVER_POWER_FAILED(NotificationCategory.SERVER, NotificationSeverity.WARNING, NotificationDestination.HOME, "Power operation failed"),
    SERVER_SHUTDOWN(NotificationCategory.SERVER, NotificationSeverity.INFO, NotificationDestination.HOME, "Server shut down"),
    SERVER_RESTARTING(NotificationCategory.SERVER, NotificationSeverity.INFO, NotificationDestination.HOME, "Server restarting"),
    SERVER_OFFLINE(NotificationCategory.SERVER, NotificationSeverity.WARNING, NotificationDestination.HOME, "Server offline"),
    SERVER_UNREACHABLE(NotificationCategory.SERVER, NotificationSeverity.WARNING, NotificationDestination.HOME, "Server unreachable"),
    SERVER_ONLINE(NotificationCategory.SERVER, NotificationSeverity.INFO, NotificationDestination.HOME, "Server back online"),
    SERVER_DISCONNECTED(NotificationCategory.SERVER, NotificationSeverity.HIGH, NotificationDestination.HOME, "Unexpected server disconnect"),
    USB_CONNECTED(NotificationCategory.DEVICE, NotificationSeverity.INFO, NotificationDestination.DEVICES, "USB device connected"),
    USB_DISCONNECTED(NotificationCategory.DEVICE, NotificationSeverity.INFO, NotificationDestination.DEVICES, "USB device disconnected"),
    EXTERNAL_DRIVE_DISCONNECTED(NotificationCategory.DEVICE, NotificationSeverity.WARNING, NotificationDestination.DEVICES, "External drive disconnected"),
    HARDWARE_FAILURE(NotificationCategory.DEVICE, NotificationSeverity.CRITICAL, NotificationDestination.DEVICES, "Hardware failure detected"),
    CPU_TEMPERATURE_CRITICAL(NotificationCategory.DEVICE, NotificationSeverity.CRITICAL, NotificationDestination.DEVICES, "Critical CPU temperature"),
    SERVICE_FAILURE(NotificationCategory.SERVICE, NotificationSeverity.HIGH, NotificationDestination.SERVICE, "System service failed"),
    CONTAINER_FAILURE(NotificationCategory.PODMAN, NotificationSeverity.HIGH, NotificationDestination.PODMAN, "Podman container failed"),
    CONTAINER_UNHEALTHY(NotificationCategory.PODMAN, NotificationSeverity.WARNING, NotificationDestination.PODMAN, "Podman container is unhealthy"),
    CONTAINER_UPDATE_AVAILABLE(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.APP_UPDATES, "Container update available"),
    CONTAINER_UPDATE_COMPLETED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.APP_UPDATES, "Container update completed"),
    CONTAINER_UPDATE_FAILED(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.APP_UPDATES, "Container update failed"),
    APP_UNAVAILABLE(NotificationCategory.APP, NotificationSeverity.WARNING, NotificationDestination.APPS, "Application unavailable"),
    APP_INSTALL_FAILED(NotificationCategory.APP, NotificationSeverity.HIGH, NotificationDestination.APPS, "Application installation failed"),
    BACKUP_FAILED(NotificationCategory.BACKUP, NotificationSeverity.HIGH, NotificationDestination.BACKUP, "Backup failed"),
    BACKUP_COMPLETED(NotificationCategory.BACKUP, NotificationSeverity.INFO, NotificationDestination.BACKUP, "Backup completed"),
    BACKUP_CLEANUP_FAILED(NotificationCategory.BACKUP, NotificationSeverity.HIGH, NotificationDestination.BACKUP, "Snapshot cleanup failed"),
    BACKUP_LOW_SPACE(NotificationCategory.BACKUP, NotificationSeverity.WARNING, NotificationDestination.BACKUP, "Root filesystem space is low"),
    BACKUP_PROTECTION_DISABLED(NotificationCategory.BACKUP, NotificationSeverity.WARNING, NotificationDestination.BACKUP, "Automatic snapshots are disabled"),
    SYSTEM_UPDATES_AVAILABLE(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.UPDATES, "System updates available"),
    SECURITY_UPDATES_AVAILABLE(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.UPDATES, "Security updates available"),
    SYSTEM_UPDATE_STARTED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.UPDATES, "System update started"),
    SYSTEM_UPDATE_COMPLETED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.UPDATES, "System update completed"),
    SYSTEM_UPDATE_FAILED(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.UPDATES, "System update failed"),
    SYSTEM_RESTART_RECOMMENDED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.UPDATES, "Restart recommended"),
    APP_UPDATES_AVAILABLE(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.APP_UPDATES, "Application updates available"),
    APP_INSTALL_COMPLETED(NotificationCategory.APP, NotificationSeverity.INFO, NotificationDestination.APPS, "Application installation completed"),
    CERTIFICATE_EXPIRING(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.CERTIFICATES, "Application certificate expires soon"),
    CERTIFICATE_EXPIRED(NotificationCategory.MAINTENANCE, NotificationSeverity.HIGH, NotificationDestination.CERTIFICATES, "Application certificate expired"),
    CERTIFICATE_RENEWAL_FAILED(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.CERTIFICATES, "Certificate renewal failed"),
    CERTIFICATE_RENEWED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.CERTIFICATES, "Application certificate renewed"),
    CERTIFICATE_CONFIGURATION_FAILED(NotificationCategory.MAINTENANCE, NotificationSeverity.WARNING, NotificationDestination.CERTIFICATES, "Private HTTPS configuration failed"),
    STORAGE_HEALTH_TEST_COMPLETED(NotificationCategory.MAINTENANCE, NotificationSeverity.INFO, NotificationDestination.STORAGE, "Storage health test completed"),
}

/** Builds display copy for structured events. Receiving an event remains a separate, explicit operation. */
object ServerEventTemplates {
    fun create(
        id: String,
        serverId: String,
        serverName: String,
        type: ServerEventType,
        timestamp: Long,
        resourceId: String? = null,
        detail: String = "",
        ongoingKey: String? = null,
        source: ServerEventSource = ServerEventSource.ARCH_AGENT,
    ): ServerEvent {
        val message = detail.trim().ifEmpty { "${type.title}." }
        return ServerEvent(id, serverId, serverName, type, "$serverName — $message", timestamp, resourceId, ongoingKey, source)
    }

    fun demoDiskFailure(serverId: String, timestamp: Long) = create(
        id = "demo-disk-failure",
        serverId = serverId,
        serverName = "arch-home",
        type = ServerEventType.DISK_FAILURE,
        timestamp = timestamp,
        resourceId = "/dev/sdb",
        detail = "Seagate IronWolf /dev/sdb has failed. Media RAID 1 is degraded.",
        source = ServerEventSource.DEMO,
    )
}
