package io.nexora.mock

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ripple
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import io.nexora.mock.certificates.CertificateManagerScreen
import io.nexora.mock.certificates.CertificateTarget
import io.nexora.mock.ssh.SshConnectAttempt
import io.nexora.mock.ssh.SshTransport
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.auth.PairedConnection
import io.nexora.mock.auth.AuthState
import io.nexora.mock.auth.AuthResult
import io.nexora.mock.auth.SshTarget
import io.nexora.mock.backup.BackupAdministratorDialog
import io.nexora.mock.backup.BackupState
import io.nexora.mock.backup.SystemBackupModel
import io.nexora.mock.backup.SystemBackupScreen
import io.nexora.mock.terminal.SshTerminalModel
import io.nexora.mock.terminal.SshTerminalScreen
import io.nexora.mock.auth.admin.AccountScreen
import io.nexora.mock.auth.PairedAuthRepository
import io.nexora.mock.auth.notificationScope
import io.nexora.mock.design.NexoraRefreshBox
import io.nexora.mock.apps.live.DiscoverRepository
import io.nexora.mock.apps.live.LiveAppsScreen
import io.nexora.mock.apps.live.LiveAppsRepository
import io.nexora.mock.apps.live.PodmanRequest
import io.nexora.mock.apps.live.PodmanStatus
import io.nexora.mock.apps.live.launcherServerId
import io.nexora.mock.apps.live.managedDiscoverUrl
import io.nexora.mock.apps.live.updateEvents
import kotlinx.coroutines.launch
import io.nexora.mock.design.*
import io.nexora.mock.extras.*
import io.nexora.mock.files.data.PreferencesFilesStore
import io.nexora.mock.files.live.LiveFilesHistory
import io.nexora.mock.files.live.SftpFilesModel
import io.nexora.mock.files.ui.FilesScreen
import io.nexora.mock.home.*
import io.nexora.mock.monitoring.*
import io.nexora.mock.notifications.data.PersistentNotificationsRepository
import io.nexora.mock.notifications.data.ServerEventTemplates
import io.nexora.mock.notifications.data.ServerEventType
import io.nexora.mock.notifications.ui.NotificationPermissionScreen
import io.nexora.mock.notifications.data.LiveAlertDelivery
import io.nexora.mock.notifications.data.LiveAlertPage
import io.nexora.mock.notifications.data.LiveNotificationWorker
import io.nexora.mock.notifications.ui.LiveAlertSettings
import io.nexora.mock.notifications.ui.LiveAlertsScreen
import io.nexora.mock.notifications.ui.TestNotificationScreen
import io.nexora.mock.settings.*
import io.nexora.mock.ssh.DiscoverSsh
import io.nexora.mock.system.LiveServicesScreen
import io.nexora.mock.updates.SystemUpdateTerminal
import io.nexora.mock.updates.SystemUpdatesModel
import io.nexora.mock.updates.SystemUpdatesScreen
import io.nexora.mock.updates.SystemUpdatesState
import io.nexora.mock.updates.UpdateJobStatus
import io.nexora.mock.raid.ui.RaidStorageScreen
import io.nexora.mock.raid.ui.StorageLogsScreen
import io.nexora.mock.driveprotection.DRIVE_PROTECTION
import io.nexora.mock.driveprotection.DriveProtectionConnection
import io.nexora.mock.driveprotection.ProtectionScreen
import io.nexora.mock.driveprotection.protectionId
import io.nexora.mock.raid.provision.StorageProvisioning
import io.nexora.mock.widgets.WidgetRefresh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val WordmarkFont = FontFamily(Font(R.font.nexora_matrix))

internal enum class Destination(val glyph: DashGlyph?) {
    Home(null), Apps(DashGlyph.Apps), System(DashGlyph.Services), Files(DashGlyph.Files), Terminal(DashGlyph.Terminal)
}

/** Migrate saved navigation from the older drill-down without stranding Back on an obsolete item. */
internal fun restoreRoutes(
    stack: List<String>, drives: Set<String>, arrays: Set<String> = emptySet(),
    aliases: Map<String, String> = emptyMap(), inventoryReady: Boolean = true,
): ArrayList<String> {
    val routes = arrayListOf<String>()
    for (old in stack) {
        val route = when {
            old == "Storage demo" -> "Storage"
            old == "Certificates demo" -> "Certificates"
            !inventoryReady -> old
            old == "More" -> "Settings"
            old == "Processes" -> "Certificates"
            old == "Authorize storage" -> "Storage"
            old.startsWith("volume:") || old.startsWith("drive:") -> {
                val id = old.substringAfter(':')
                val resolved = aliases[id] ?: id
                if (resolved in drives) "drive:$resolved" else "Storage"
            }
            old.startsWith("array:") -> if (old.substringAfter(':') in arrays) old else "Storage"
            old.startsWith("partition:") || old.startsWith("filesystem:") || old.startsWith("mount:") -> "Storage"
            else -> old
        }
        if (route != routes.lastOrNull()) routes.add(route)
    }
    if (routes.isEmpty()) routes.add("Home")
    return routes
}

// Retained for the standalone reference snapshot screen.
internal enum class SystemPage { Services, Storage }
private val sections = listOf("Services", "Storage", "Certificates", "Network", "Hardware", "Administration")
private const val FAILED = "Failed services"
private const val NOTIFICATIONS = "Notifications"
private const val NOTIFICATION_SETTINGS = "Notification Settings"
private const val NOTIFICATION_PERMISSION = "Notification permission"
private const val TEST_NOTIFICATION = "Test Notification"
private const val BACKUP_SESSION = "Snapshot operation"
private val notificationRoutes = setOf(NOTIFICATIONS, NOTIFICATION_SETTINGS, NOTIFICATION_PERMISSION, TEST_NOTIFICATION)
private data class AppUpdatesSummary(val count: Int? = null, val complete: Boolean = false)

private suspend fun readAppUpdatesSummary(
    repository: LiveAppsRepository, session: String, force: Boolean = false,
): AppUpdatesSummary {
    val status = try {
        PodmanStatus.decode(repository.load(session, PodmanRequest.status(), 30_000, force = force))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return AppUpdatesSummary()
    }
    val contexts = status.contexts.filter { it.rootless }
    var complete = status.installed && contexts.isNotEmpty()
    var observedCount: Int? = null
    for (owner in contexts) {
        try {
            val report = repository.load(session, PodmanRequest.updates(owner.id), 15_000, force = force)
            val recent = (System.currentTimeMillis() - report.optLong("checked_at_ms")) in 0..21_600_000
            val verified = report.optBoolean("all_checked") && recent && !report.optBoolean("stale") &&
                !report.optBoolean("checking")
            val items = report.optJSONArray("items")
            complete = complete && verified && items != null
            if (items != null) {
                val available = (0 until items.length()).count {
                    items.optJSONObject(it)?.optString("state") == "available"
                }
                if (verified || available > 0) observedCount = (observedCount ?: 0) + available
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
        }
    }
    return AppUpdatesSummary(observedCount, complete)
}

private fun rootFor(route: String) = when {
    route in sections || route == "Logs" || route == "Storage logs" || route == FAILED || route.startsWith("unit:") ||
        route.startsWith("drive:") || route.startsWith("array:") ||
        route == DRIVE_PROTECTION || route.startsWith("$DRIVE_PROTECTION:") -> Destination.System
    route == "Apps" -> Destination.Apps
    route == "Terminal" -> Destination.Terminal
    route == "Files" -> Destination.Files
    else -> Destination.Home
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun NexoraApp(
    model: DashboardViewModel,
    notifications: PersistentNotificationsRepository,
    development: Boolean,
    auth: AuthState.SignedIn,
    connection: PairedConnection,
    terminal: SshTerminalModel,
    sftp: SftpFilesModel,
    unlockFiles: () -> Unit,
    allowTerminal: () -> Boolean,
    saveSshTarget: suspend (SshTarget) -> AuthResult,
    onReconnect: () -> Unit,
    onSignOut: () -> Unit,
    onChangeServer: () -> Unit,
    onForgetServer: () -> Unit,
    powerPending: Boolean,
    powerMessage: String?,
    loadPower: suspend () -> PowerStatus,
    requestPower: (PowerCommand, PowerStatus) -> Unit,
    incomingLink: NexoraLink?,
    onLinkHandled: (NexoraLink) -> Unit,
    updatesModel: SystemUpdatesModel,
    updatePackages: suspend (Boolean) -> JSONObject,
    backupModel: SystemBackupModel,
    fetchBackup: suspend () -> JSONObject,
    liveAdministration: @Composable (Modifier) -> Unit,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val alerts by notifications.state.collectAsStateWithLifecycle()
    val prefs = state.display
    val profile = state.profile?.copy(name = connection.server?.name ?: "Nexora server", address = connection.pairing.address)
    val holder = rememberSaveableStateHolder()
    val shellMotion = LocalNexoraMotionEnabled.current
    var routeDirection by remember { mutableIntStateOf(1) }
    var systemSection by rememberSaveable(profile?.id) { mutableStateOf("Services") }
    var stack by rememberSaveable { mutableStateOf(arrayListOf("Home")) }
    val metrics = remember(model.metrics, auth.session.id, connection.pairing) {
        model.metrics.forSession(auth.session.id, connection.pairing)
    }
    val raid by metrics.storage.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val liveAuth = remember(context) { PairedAuthRepository.forContext(context) }
    val liveAlerts = remember(context) { LiveAlertDelivery(context) }
    val alertScope = notificationScope(connection.pairing, auth.account.username, auth.session.administratorId)
    var alertPage by remember(alertScope, auth.session.id) { mutableStateOf<LiveAlertPage?>(null) }
    var alertError by remember(alertScope, auth.session.id) { mutableStateOf<String?>(null) }
    var alertRefresh by remember(alertScope) { mutableIntStateOf(0) }
    var alertRefreshing by remember(alertScope) { mutableStateOf(false) }
    fun refreshAlerts() {
        if (alertRefreshing) return
        alertRefreshing = true
        alertRefresh++
    }
    val alertLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(alertScope, auth.session.id, alertRefresh, alertLifecycle) {
        LiveNotificationWorker.schedule(context)
        alertLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    val page = LiveAlertPage.parse(liveAuth.notificationSync(auth.session.id))
                    alertPage = page
                    alertError = null
                    withContext(Dispatchers.IO) { liveAlerts.observe(alertScope, page) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    alertError = "Server notifications are unavailable. Reconnect and retry."
                } finally {
                    alertRefreshing = false
                }
                kotlinx.coroutines.delay(15_000)
            }
        }
    }
    val permissionPrefs = remember(context) { context.getSharedPreferences("nexora_notification_permission", Context.MODE_PRIVATE) }
    var requestedPermission by rememberSaveable { mutableStateOf(permissionPrefs.getBoolean("requested", false)) }
    var pendingTestProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var linkedNic by rememberSaveable { mutableStateOf<String?>(null) }
    val appsServerId = launcherServerId(connection.pairing)
    val discoverSsh = remember(context) { DiscoverSsh(context) }
    val certificateSsh = remember(context) { SshTransport(context.applicationContext) }
    val currentDiscoverAccess by rememberUpdatedState(allowTerminal)
    val discover = remember(discoverSsh, auth.session.id, connection.pairing) {
        val pairing = connection.pairing
        pairing.ssh?.let { target ->
            DiscoverRepository(storageAccount = target.username, authorizeStorage = { drive, onPassword ->
                discoverSsh.prepareStorage(pairing, drive, { currentDiscoverAccess() }, onPassword)
            }) { request ->
                val response = discoverSsh.request(pairing, request) { currentDiscoverAccess() }
                if (request.optString("action") == "status" && response.optBoolean("ok") &&
                    response.optString("state") in setOf("access_required", "ready")) {
                    val port = response.optJSONObject("config")?.optInt("port")
                    if (port != null && port in 1..65535) {
                        val url = try {
                            withContext(Dispatchers.IO) {
                                SshConnectAttempt().use { attempt ->
                                    managedDiscoverUrl(JSONObject(certificateSsh.certificatesStatus(pairing, null,
                                        attempt) { currentDiscoverAccess() }), pairing.ip, port)
                                }
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        if (url != null) response.put("state", "ready").put("url", url)
                            .put("message", "Private HTTPS is available.")
                    }
                }
                response
            }
        }
    }
    var appTab by rememberSaveable(appsServerId) { mutableIntStateOf(0) }
    var appsShortcut by rememberSaveable(appsServerId) { mutableIntStateOf(0) }
    var appMessage by remember { mutableStateOf("") }
    val appSnackbar = remember(profile?.id) { SnackbarHostState() }
    val restored = remember(stack, raid.devices, raid.loading, raid.error) {
        // Preserve a pending route until the authenticated inventory is available.
        restoreRoutes(stack,
            raid.devices.filter { it.raid == null }.mapTo(mutableSetOf()) { it.id },
            raid.devices.filter { it.raid != null }.mapTo(mutableSetOf()) { it.id },
            inventoryReady = !raid.loading && raid.error == null,
        )
    }
    LaunchedEffect(restored) { if (stack != restored) stack = restored }
    val route = restored.last()
    val resourcePaging = rememberHistoryPaging(prefs.range, route, linkedNic, prefs.nicId)
    val protectionVisible = route == DRIVE_PROTECTION || route.startsWith("$DRIVE_PROTECTION:")
    val protection = DriveProtectionConnection(connection.pairing, auth.session.id, profile?.id,
        profile?.name ?: "Nexora server", notifications, allowTerminal, protectionVisible)
    val cpuDetail = route == "metric:Cpu" || route == "metric:Temperature"
    var thermalRefresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var applicationSummary by remember(auth.session.id) { mutableStateOf(AppUpdatesSummary()) }
    LaunchedEffect(route == "Home", auth.session.id, lifecycle) {
        if (route != "Home") return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                applicationSummary = readAppUpdatesSummary(model.liveApps, auth.session.id)
                delay(45_000)
            }
        }
    }
    val cpuRange = when {
        cpuDetail -> prefs.range
        route == "Home" -> MonitorRange.FifteenMinutes
        else -> null
    }
    val cpu by metrics.cpu.collectAsStateWithLifecycle()
    val memory by metrics.memory.collectAsStateWithLifecycle()
    val memoryDetail = route == "metric:Ram" || route == "metric:Swap"
    val memoryRange = when {
        memoryDetail -> prefs.range
        route == "Home" -> MonitorRange.FifteenMinutes
        else -> null
    }
    val storageAccess by rememberUpdatedState(allowTerminal)
    val provisioning = remember(auth.session.id, connection.pairing, scope, lifecycle) {
        StorageProvisioning(context, scope, connection.pairing) {
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && storageAccess()
        }
    }
    val provisionState by provisioning.state.collectAsStateWithLifecycle()
    val provisionVisible = route == "Storage" || route == "Storage logs" || route.startsWith("drive:") || route.startsWith("array:")
    LaunchedEffect(provisioning, lifecycle, provisionVisible) {
        if (provisionVisible) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                provisioning.observe()
            } finally {
                provisioning.leaveStorage()
            }
        }
    }
    if (provisionVisible && provisionState.awaitingPassword) {
        BackupAdministratorDialog(provisionState.account, provisioning::providePassword, purpose = "storage operation")
    }
    val observedPhysicalIds = remember(provisioning) { mutableSetOf<String>() }
    var physicalBaseline by remember(provisioning) { mutableStateOf(false) }
    val observedMounts = remember(provisioning) { mutableSetOf<String>() }
    val degradedArrays = remember(provisioning) { mutableSetOf<String>() }
    val observedScrubs = remember(provisioning) { mutableMapOf<String, Pair<String?, String?>>() }
    LaunchedEffect(provisionState, raid, profile?.id) {
        val current = profile ?: return@LaunchedEffect
        if (!provisionState.fresh || !storageAccess()) return@LaunchedEffect
        val fingerprint = connection.pairing.fingerprint
        val storageReading = raid
        val storageAt = storageReading.at
        fun storageEvent(id: String, type: ServerEventType, at: Long, message: String, ongoing: String? = null) {
            notifications.accept(ServerEventTemplates.create("provision:$fingerprint:$id",
                current.id, current.name, type, at, detail = message, ongoingKey = ongoing))
        }
        for (drive in provisionState.drives) {
            if (observedPhysicalIds.add(drive.id) && physicalBaseline) {
                storageEvent("detected:${drive.id}", ServerEventType.STORAGE_DRIVE_DETECTED,
                    provisionState.serverAt, "${drive.model} at ${drive.device}.")
            }
        }
        physicalBaseline = true
        for (array in provisionState.arrays) {
            val previous = observedScrubs.put(array.uuid, array.status to array.started)
            val summary = array.errorSummary
            if (previous != null && previous != (array.status to array.started) &&
                array.status == "finished" && array.started != null && summary != null) {
                val type = if (summary.equals("no errors found", true)) ServerEventType.STORAGE_SCRUB_COMPLETED
                    else ServerEventType.STORAGE_SCRUB_ERRORS
                storageEvent("scrub:${array.uuid}:${array.started}", type, provisionState.serverAt,
                    "${array.target} · $summary")
            }
        }
        if (storageAt != null && storageReading.error == null && !storageReading.loading) {
            for (device in storageReading.devices) {
                val array = device.raid ?: continue
                val ongoing = "raid-members:$fingerprint:${device.id}"
                val missing = array.members.count { it.state.equals("missing", true) }
                if (array.health.equals("degraded", true) || missing > 0) {
                    if (degradedArrays.add(device.id)) {
                        storageEvent("raid:${device.id}:${storageAt.toEpochMilli()}", ServerEventType.RAID_DEGRADED,
                            storageAt.toEpochMilli(), "${device.model.ifBlank { device.name }} · ${array.level}", ongoing)
                    }
                } else if (array.configured != null && array.active == array.configured && array.failed == 0) {
                    degradedArrays.remove(device.id)
                    notifications.resolveOngoing(current.id, ongoing)
                }
            }
        }
        val deletedFilesystems = provisionState.jobs
            .filter { it.isDeletion && it.status == "succeeded" }.mapNotNull { it.fsid }.toSet()
        for (job in provisionState.jobs) {
            if (job.isDeletion || job.isScrub) continue
            val type = when (job.status) {
                "succeeded" -> ServerEventType.STORAGE_PROVISIONED
                "failed", "partial", "interrupted" -> ServerEventType.STORAGE_PROVISION_FAILED
                else -> continue
            }
            storageEvent("job:${job.id}", type, job.finished ?: provisionState.serverAt,
                "${job.name} · ${job.error ?: job.target}")
            if (job.status == "succeeded" && storageReading.error == null && !storageReading.loading && storageAt != null) {
                val ongoing = "provision-mount:$fingerprint:${job.id}"
                if (job.fsid in deletedFilesystems) {
                    observedMounts.remove(job.id)
                    notifications.resolveOngoing(current.id, ongoing)
                    continue
                }
                val mounted = storageReading.devices.any { device -> device.filesystems.any { job.target in it.mounts } }
                if (mounted) {
                    observedMounts.add(job.id)
                    notifications.resolveOngoing(current.id, ongoing)
                } else if (observedMounts.remove(job.id)) {
                    storageEvent("mount:${job.id}:${storageAt.toEpochMilli()}", ServerEventType.STORAGE_DISCONNECTED,
                        storageAt.toEpochMilli(), "${job.target} is unavailable.", ongoing)
                }
            }
        }
    }
    var storageInventoryRefresh by remember(auth.session.id) { mutableIntStateOf(0) }
    var storagePull by remember(auth.session.id) { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    fun refreshStorage(includeOperations: Boolean = true) {
        if (storagePull != null) return
        val request = CompletableDeferred<Unit>()
        storagePull = request
        metrics.expireStorageInventory()
        storageInventoryRefresh++
        scope.launch {
            try {
                withTimeoutOrNull(15_000) {
                    coroutineScope {
                        if (includeOperations && connection.pairing.ssh != null) launch { provisioning.refreshNow() }
                        request.await()
                    }
                }
            } finally {
                if (storagePull === request) storagePull = null
            }
        }
    }
    var presentedStorageResult by rememberSaveable(auth.session.id) { mutableStateOf<String?>(null) }
    var observedStorageChange by remember(auth.session.id) { mutableStateOf(0L) }
    val latestStorageChange = provisionState.latestStorageChange
    val storageResult = provisionState.jobs.firstOrNull {
        it.id == provisionState.trackedJobId && it.status in setOf("succeeded", "failed", "partial", "interrupted")
    }
    LaunchedEffect(provisionState.fresh, storageResult?.id, latestStorageChange, metrics) {
        if (!provisionState.fresh) return@LaunchedEffect
        val newResult = storageResult?.takeUnless { presentedStorageResult == it.id }
        if (latestStorageChange > observedStorageChange || newResult != null) {
            observedStorageChange = maxOf(observedStorageChange, latestStorageChange)
            metrics.expireStorageInventory()
            storageInventoryRefresh++
        }
        if (newResult != null) {
            presentedStorageResult = newResult.id
            if (newResult.status == "succeeded") appMessage = "${newResult.name} · Storage operation completed"
        }
    }
    val completedRaidDeletions = provisionState.jobs.filter { it.isDeletion && it.status == "succeeded" }.map { it.id }
    LaunchedEffect(provisionState.fresh, completedRaidDeletions) {
        if (provisionState.fresh && completedRaidDeletions.isNotEmpty() && storageAccess()) backupModel.refresh()
    }
    val backupObserved by backupModel.state.collectAsStateWithLifecycle()
    val backup = backupObserved.takeIf { backupModel.belongsTo(auth.session.id, connection.pairing) } ?: BackupState()
    val backupVisible = route == "Backup" || route == BACKUP_SESSION
    LaunchedEffect(backupVisible, backupModel) { backupModel.setBackupVisible(backupVisible) }
    val currentBackupVisible by rememberUpdatedState(backupVisible)
    val currentBackupAccess by rememberUpdatedState(allowTerminal)
    val currentBackupFetch by rememberUpdatedState(fetchBackup)
    LaunchedEffect(backupModel, lifecycle, auth.session.id, connection.pairing) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            backupModel.observe(auth.session.id, connection.pairing, { currentBackupAccess() },
                { currentBackupFetch() }, { currentBackupVisible })
        }
    }
    LaunchedEffect(backupVisible) { if (backupVisible) backupModel.refresh() }
    val observedUpdates by updatesModel.state.collectAsStateWithLifecycle()
    val updates = observedUpdates.takeIf { updatesModel.belongsTo(auth.session.id, connection.pairing) }
        ?: SystemUpdatesState()
    val currentUpdateAccess by rememberUpdatedState(allowTerminal)
    val currentUpdatePackages by rememberUpdatedState(updatePackages)
    var resumedUpdate by rememberSaveable(auth.session.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(updatesModel, lifecycle, auth.session.id, connection.pairing) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            updatesModel.bind(SystemUpdatesModel.Access(
                auth.session.id, connection.pairing, { currentUpdateAccess() },
                { currentUpdatePackages(it) },
            ))
            try {
                updatesModel.observe()
            } finally {
                updatesModel.offline()
            }
        }
    }
    val servicesRoute = route == "Services" || route == FAILED || route.startsWith("unit:")
    val certificatesRoute = route == "Certificates"
    val services by metrics.services.collectAsStateWithLifecycle()
    if (servicesRoute) {
        LaunchedEffect(metrics, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { metrics.observeServices() }
        }
    }
    val storageRoute = route == "Storage" || route.startsWith("drive:") || route.startsWith("array:")
    val performance = rememberSaveable(route) { mutableStateOf<String?>(null) }
    var storageRange by rememberSaveable { mutableStateOf(MonitorRange.FifteenMinutes) }
    val storagePaging = rememberHistoryPaging(storageRange, route, performance.value)
    if (storageRoute || route == "Home" || route == "Hardware" || route == "metric:Temperature" ||
        route == "Files") {
        val selection by rememberUpdatedState(performance.value to storagePaging.request)
        LaunchedEffect(metrics, lifecycle, auth.session.id, thermalRefresh, storageInventoryRefresh) {
            val request = storagePull
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeStorageWindows(snapshotFlow { selection }) { request?.complete(Unit) }
            }
        }
    }
    val network by metrics.network.collectAsStateWithLifecycle()
    val networkDetail = route == "Network" || route == "metric:Network"
    if (route == "Home" || networkDetail) {
        val window = if (networkDetail) resourcePaging.request else HistoryRequest(MonitorRange.FifteenMinutes)
        val request by rememberUpdatedState(window to (linkedNic ?: prefs.nicId))
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeNetworkWindow(snapshotFlow { request })
            }
        }
    }
    if (cpuRange != null || route == "Hardware") {
        val request = cpuRange?.let { if (cpuDetail) resourcePaging.request else HistoryRequest(it) }
        val visibleRequest by rememberUpdatedState(request to if (route == "metric:Temperature") 9_000L else 3_000L)
        LaunchedEffect(metrics, lifecycle, auth.session.id, thermalRefresh) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeCpuWindow(snapshotFlow { visibleRequest })
            }
        }
    }
    if (memoryRange != null || route == "Hardware") {
        val request = memoryRange?.let { if (memoryDetail) resourcePaging.request else HistoryRequest(it) }
        val visibleRange by rememberUpdatedState(request)
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeMemoryWindow(snapshotFlow { visibleRange })
            }
        }
    }
    var refreshingPage by remember(auth.session.id, route) { mutableStateOf(false) }
    val refreshTargets = when {
        route == "Home" -> listOf(RefreshMetric.Cpu, RefreshMetric.Memory, RefreshMetric.Network)
        route == "Hardware" -> listOf(RefreshMetric.Cpu, RefreshMetric.Memory)
        servicesRoute -> listOf(RefreshMetric.Services)
        networkDetail -> listOf(RefreshMetric.Network)
        route == "metric:Ram" || route == "metric:Swap" -> listOf(RefreshMetric.Memory)
        cpuDetail -> listOf(RefreshMetric.Cpu)
        else -> emptyList()
    }
    fun refreshVisiblePage() {
        if (refreshingPage) return
        refreshingPage = true
        if (route == "Home" || route == "Hardware" || route == "metric:Temperature") {
            refreshStorage(includeOperations = false)
        }
        scope.launch {
            try {
                coroutineScope {
                    refreshTargets.forEach { target -> launch { metrics.refresh(target) } }
                    if (route == "Home") launch {
                        val summary = readAppUpdatesSummary(model.liveApps, auth.session.id, force = true)
                        applicationSummary = if (summary.count == null && !summary.complete) {
                            applicationSummary.copy(complete = false)
                        } else summary
                    }
                }
            } finally {
                refreshingPage = false
            }
        }
    }
    LaunchedEffect(route) { if (route in sections) systemSection = route }
    var toolsMenu by remember { mutableStateOf(false) }
    var hostSheet by rememberSaveable { mutableStateOf(false) }
    var powerSheet by rememberSaveable { mutableStateOf(false) }
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    fun open(next: String) {
        if (route != next) {
            routeDirection = 1
            linkedNic = null
            stack = ArrayList(stack + next)
        }
    }
    LaunchedEffect(updates.job?.id, updates.job?.status) {
        val active = updates.job?.takeIf { it.status == UpdateJobStatus.Active } ?: return@LaunchedEffect
        if (resumedUpdate != active.id) {
            resumedUpdate = active.id
            if (route == "Home") open("Updates")
        }
    }
    fun back() {
        if (stack.size > 1) {
            routeDirection = -1
            linkedNic = null
            stack = ArrayList(stack.dropLast(1))
        }
    }
    fun inspectStorage(id: String) {
        val device = raid.devices.find { it.id == id } ?: return
        open(if (device.raid != null) "array:$id" else "drive:$id")
    }
    fun switchRoot(dest: Destination) {
        routeDirection = dest.ordinal.compareTo(rootFor(route).ordinal)
        linkedNic = null
        val root = if (dest == Destination.System) systemSection.takeIf { it in sections } ?: sections.first() else dest.name
        stack = if (root == "Home") arrayListOf(root) else arrayListOf("Home", root)
    }
    fun followLink(link: NexoraLink, replace: Boolean) {
        if (link.profileId != null && link.profileId != profile?.id) return
        routeDirection = 1
        val base = if (replace) listOf("Home") else stack.toList()
        val steps = when (link.destination) {
            "cpu" -> listOf("metric:Cpu")
            "ram" -> listOf("metric:Ram")
            "network" -> listOf("Network")
            "storage" -> listOf("Storage")
            "drive-protection" -> listOf("Storage", link.resourceId?.takeIf(protectionId::matches)?.let {
                "$DRIVE_PROTECTION:$it"
            } ?: DRIVE_PROTECTION)
            "raid" -> listOfNotNull("Storage", link.resourceId?.let { "array:$it" })
            "services" -> listOf("Services")
            "service" -> listOfNotNull("Services", link.resourceId?.let { "unit:$it" })
            "podman", "apps", "app-updates" -> {
                switchRoot(Destination.Apps)
                // Explicit shortcuts open their target tab. Ordinary tab switches keep the current Apps page.
                appsShortcut++
                appTab = when (link.destination) { "podman" -> 2; "app-updates" -> 1; else -> 0 }
                listOf("Apps")
            }
            "devices" -> listOf("Hardware")
            "logs" -> listOf("Logs")
            "updates" -> listOf("Updates")
            "backup" -> listOf("Backup")
            "certificates" -> listOf("Certificates")
            "notifications" -> listOf(NOTIFICATIONS)
            "administration" -> listOf("Administration")
            "files" -> { switchRoot(Destination.Files); listOf("Files") }
            else -> listOf("Home")
        }
        stack = steps.fold(ArrayList(base)) { routeStack, next ->
            if (routeStack.lastOrNull() != next) routeStack.add(next)
            routeStack
        }
        linkedNic = link.resourceId?.takeIf { id -> link.destination == "network" && id.length in 1..15 && id.none(Char::isISOControl) }
        link.eventId?.let { id -> scope.launch(Dispatchers.IO) { notifications.markRead(id) } }
    }
    LaunchedEffect(incomingLink, profile?.id) {
        if (incomingLink != null && profile != null) {
            val widgetResource = incomingLink.resourceId?.takeIf {
                incomingLink.destination == "network" && it.startsWith("widget-instance:")
            }
            val resolvedLink = if (widgetResource != null) {
                val interfaceId = withContext(Dispatchers.IO) {
                    WidgetRefresh.linkedInterface(context, widgetResource.removePrefix("widget-instance:").toIntOrNull())
                }
                incomingLink.copy(resourceId = interfaceId)
            } else incomingLink
            followLink(resolvedLink, replace = true)
            onLinkHandled(incomingLink)
        }
    }
    fun hasPermission(): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    LaunchedEffect(route, alertPage != null, incomingLink) {
        if (route == "Home" && alertPage != null && incomingLink == null && !hasPermission() &&
            !requestedPermission && !permissionPrefs.getBoolean("setup_explained", false)) {
            permissionPrefs.edit().putBoolean("setup_explained", true).apply()
            open(NOTIFICATION_PERMISSION)
        }
    }
    fun sendTest(profileId: String) {
        if (!development) return
        scope.launch {
            appMessage = withContext(Dispatchers.IO) { notifications.sendDemo(profileId) }.message
        }
    }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingTestProfile
        pendingTestProfile = null
        if (granted && pending != null && pending == profile?.id) sendTest(pending)
    }
    fun openAndroidNotificationSettings() {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
    fun persistSetting(change: () -> Boolean) {
        scope.launch {
            if (!withContext(Dispatchers.IO) { change() }) appMessage = "Could not save notification changes."
        }
    }
    var backOffset by remember { mutableFloatStateOf(0f) }
    var trackingBack by remember { mutableStateOf(false) }
    val backPreview = animateFloatAsState(
        backOffset, if (trackingBack) snap() else NexoraMotion.spec(NexoraMotion.Fast), label = "Back gesture",
    )
    suspend fun previewBack(events: Flow<BackEventCompat>, navigate: () -> Unit) {
        try {
            events.collect { event ->
                trackingBack = true
                backOffset = event.progress * if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
            }
            navigate()
        } catch (_: CancellationException) {
            // The current route remains live when the gesture is cancelled.
        } finally {
            trackingBack = false
            backOffset = 0f
        }
    }
    val terminalInsetsRoute = route == "Terminal" || route == BACKUP_SESSION
    val terminalImeVisible = terminalInsetsRoute && WindowInsets.isImeVisible
    PredictiveBackHandler(enabled = stack.size > 1 && profile != null && !terminalImeVisible) { events ->
        previewBack(events, ::back)
    }
    val isSection = route in sections || route == FAILED
    val isRoot = route in listOf("Home", "Apps", "Files", "Terminal") || isSection
    val inspected = route.substringAfter(':')
    val title = when {
        protectionVisible -> DRIVE_PROTECTION
        route.startsWith("drive:") || route.startsWith("array:") -> "Storage"
        route.startsWith("unit:") -> inspected
        route.startsWith("metric:") -> MonitorResource.valueOf(inspected).title
        else -> route
    }
    val action: (HomeAction) -> Unit = { event -> when (event) {
        HomeAction.Host -> hostSheet = true
        HomeAction.Power -> powerSheet = true
        HomeAction.Files -> switchRoot(Destination.Files)
        HomeAction.AppUpdates -> {
            switchRoot(Destination.Apps)
            appTab = 1
            appsShortcut++
        }
        HomeAction.FailedServices -> { holder.removeState("${profile?.id}:$FAILED"); open(FAILED) }
        else -> open(event.name)
    } }
    LaunchedEffect(appMessage) {
        if (appMessage.isNotBlank()) {
            appSnackbar.showSnackbar(appMessage)
            appMessage = ""
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(appSnackbar) },
        topBar = {
            Column {
            if (route in notificationRoutes) Spacer(Modifier.statusBarsPadding())
            else Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 2.dp).heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (isRoot || profile == null) {
                    Icon(painterResource(R.drawable.nexora_icon), null, Modifier.size(32.dp), tint = Color.Unspecified)
                    val profilePress = remember { MutableInteractionSource() }
                    Column(Modifier.weight(1f).then(if (profile != null) {
                        Modifier.motionPress(profilePress).clickable(
                            interactionSource = profilePress, indication = ripple(), onClickLabel = "Select server profile",
                        ) { hostSheet = true }
                    } else Modifier).padding(vertical = 3.dp)) {
                        Text(
                            "NEXORA", fontFamily = WordmarkFont, fontSize = 19.sp, letterSpacing = 1.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        profile?.let { Text("${it.name}  ▾", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    if (profile != null) {
                        val unread = (alertPage?.unread ?: 0) > 0
                        MotionIconButton(onClick = { open(NOTIFICATIONS) }) {
                            BadgedBox(badge = { if (unread) Badge(containerColor = MaterialTheme.colorScheme.primary) }) {
                                Icon(painterResource(R.drawable.ic_notification_bell), if (unread) "Notifications, unread" else "Notifications",
                                    Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    if (profile != null) Box {
                        MotionIconButton(onClick = { toolsMenu = true }) {
                            Icon(painterResource(R.drawable.ic_more), "Settings and host tools", Modifier.size(21.dp))
                        }
                        DropdownMenu(expanded = toolsMenu, onDismissRequest = { toolsMenu = false }) {
                            val tools = listOf("Settings" to "Appearance & settings", "Account" to "Server connection",
                                "Backup" to "Backup", "Updates" to "Updates", "Reference snapshot" to "Bundled snapshot")
                            tools.forEach { (next, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = { toolsMenu = false; open(next) })
                            }
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Power controls") }, onClick = { toolsMenu = false; powerSheet = true })
                            DropdownMenuItem(text = { Text("Sign out") }, onClick = { toolsMenu = false; onSignOut() })
                        }
                    }
                } else {
                    MotionIconButton(onClick = { dispatcher?.onBackPressed() ?: back() }, modifier = Modifier.semantics { contentDescription = "Back" }) { DashIcon(DashGlyph.Arrow, MaterialTheme.colorScheme.onSurface, Modifier.size(21.dp).rotate(180f)) }
                    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                }
            }
            if (powerPending && powerMessage != null) Text(
                powerMessage, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
            )
            if (route != "Home" && route != "Hardware" && route != "Apps" && !terminalInsetsRoute && route != "Updates" && route != "Backup" && route != "Files" && !cpuDetail && !memoryDetail && !networkDetail &&
                !storageRoute && !servicesRoute && !certificatesRoute && !protectionVisible) Text(
                "Preview data",
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
            )
            }
        },
        bottomBar = {
            if (profile != null && isRoot && !terminalImeVisible) NexoraNavigationBar(rootFor(route).ordinal, Destination.entries.size) {
                Destination.entries.forEach { dest ->
                    NexoraNavigationItem(dest.name, selected = rootFor(route) == dest, onClick = { switchRoot(dest) }) { tint ->
                        val glyph = dest.glyph
                        if (glyph != null) DashIcon(glyph, tint, Modifier.size(21.dp))
                        else Icon(painterResource(R.drawable.ic_overview), null, Modifier.size(21.dp), tint = tint)
                    }
                }
            }
        },
    ) { padding ->
        val terminalInsets = if (terminalInsetsRoute) Modifier.consumeWindowInsets(padding).imePadding() else Modifier
        val area = Modifier.padding(padding).then(terminalInsets).fillMaxSize().graphicsLayer {
            if (shellMotion) translationX = 20.dp.toPx() * backPreview.value
        }
        MotionDestination(Unit, routeDirection, area, NexoraMotion.Smooth) {
        if (profile != null) Column(Modifier.fillMaxSize()) {
            if (isSection) {
                val selected = if (route == FAILED) 0 else sections.indexOf(route)
                SecondaryScrollableTabRow(selectedTabIndex = selected, edgePadding = 6.dp) {
                    sections.forEachIndexed { i, name ->
                        val press = remember { MutableInteractionSource() }
                        Tab(
                            selected = i == selected,
                            onClick = {
                                if (route != name) {
                                    routeDirection = i.compareTo(selected)
                                    stack = ArrayList(stack.dropLast(1) + name)
                                }
                            },
                            modifier = Modifier.motionPress(press),
                            interactionSource = press,
                            text = { Text(name, maxLines = 1) },
                        )
                    }
                }
            }
            MotionDestination(
                target = route, direction = routeDirection, modifier = Modifier.weight(1f).fillMaxWidth(),
                duration = if (isRoot) NexoraMotion.Standard else NexoraMotion.Smooth,
            ) {
            holder.SaveableStateProvider("${profile.id}:$route") {
                val content = Modifier.fillMaxSize()
                val page: @Composable () -> Unit = {
                    when {
                        route == "Home" -> HomeScreen(connection, network, prefs.storageId,
                            { id -> model.display { it.copy(storageId = id) } }, { open("metric:${it.name}") }, action, content, raid, ::inspectStorage, cpu = cpu, memory = memory, systemUpdates = updates,
                            applicationUpdates = applicationSummary.count, applicationUpdatesComplete = applicationSummary.complete)
                        route == "Apps" -> key(appsShortcut) {
                            LiveAppsScreen(
                                sessionId = auth.session.id,
                                serverId = appsServerId,
                                repository = model.liveApps,
                                discover = discover,
                                appTab = appTab,
                                onTabChange = { appTab = it },
                                modifier = content,
                                onMessage = { appMessage = it },
                                onUpdateSnapshot = { snapshot ->
                                    updateEvents(snapshot, appsServerId, profile.name).forEach(notifications::accept)
                                },
                            )
                        }
                        route == "Terminal" -> SshTerminalScreen(terminal, connection, auth.session.id, allowTerminal,
                            saveSshTarget = saveSshTarget, keyboardVisible = terminalImeVisible, modifier = content)
                        route == "Settings" -> SettingsScreen(profile, prefs.theme, { theme -> model.display { it.copy(theme = theme) } }, ::open, { powerSheet = true }, content)
                        route == "Account" || route == "Edit profile" -> AccountScreen(auth, connection, onReconnect, onSignOut, onChangeServer, onForgetServer, content)
                        route == "Administration" -> liveAdministration(content)
                        route == NOTIFICATIONS -> LiveAlertsScreen(
                            alertPage, alertError, ::back, { open(NOTIFICATION_SETTINGS) }, ::refreshAlerts,
                            action = { action, id ->
                                scope.launch {
                                    try {
                                        liveAuth.notificationAction(auth.session.id, action, id)
                                        alertRefresh++
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        appMessage = "Reconnect to save this notification change on the server."
                                    }
                                }
                            },
                            open = { event ->
                                followLink(NexoraLink(event.destination, event.resource.takeIf(protectionId::matches),
                                    null, null), replace = false)
                            },
                            isRefreshing = alertRefreshing,
                        )
                        route == NOTIFICATION_SETTINGS -> LiveAlertSettings(
                            liveAlerts, alertScope, ::back,
                            requestPermission = if (hasPermission()) null else {
                                { if (requestedPermission) openAndroidNotificationSettings() else open(NOTIFICATION_PERMISSION) }
                            },
                            onTest = {
                                appMessage = if (liveAlerts.test()) "Test notification sent." else
                                    "Allow notifications in Android settings to send a test."
                            },
                        )
                        route == NOTIFICATION_PERMISSION -> NotificationPermissionScreen(
                            onEnable = {
                                back()
                                if (!hasPermission() && !requestedPermission) {
                                    requestedPermission = true
                                    permissionPrefs.edit().putBoolean("requested", true).apply()
                                    requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    val pending = pendingTestProfile
                                    pendingTestProfile = null
                                    if (hasPermission() && pending == profile.id) sendTest(pending)
                                }
                            },
                            onNotNow = { pendingTestProfile = null; back() }
                        )
                        route == TEST_NOTIFICATION && development -> TestNotificationScreen(
                            preview = ServerEventTemplates.demoDiskFailure(profile.id, 0),
                            demoSent = alerts.demoSent,
                            onBack = ::back,
                            onSend = {
                                when {
                                    hasPermission() -> sendTest(profile.id)
                                    requestedPermission -> appMessage = "Enable Nexora notifications in Android settings."
                                    else -> { pendingTestProfile = profile.id; open(NOTIFICATION_PERMISSION) }
                                }
                            },
                            onReset = { persistSetting(notifications::resetDemo) }
                        )
                        servicesRoute -> LiveServicesScreen(services, content,
                            selected = inspected.takeIf { route.startsWith("unit:") }, failedOnly = route == FAILED,
                            onInspect = { open("unit:$it") }, onAction = metrics::serviceAction)
                        protectionVisible -> ProtectionScreen(protection.report, protection.issue, protection.busy,
                            protection.canAuthorize, route.substringAfter(':', "").takeIf(protectionId::matches),
                            protection.refresh, protection.control, content, refreshing = protection.refreshing)
                        route == "Storage" || route.startsWith("drive:") || route.startsWith("array:") -> CompositionLocalProvider(
                            LocalStorageHistoryControls provides StorageHistoryControls(storagePaging) { storageRange = it },
                        ) {
                            RaidStorageScreen(
                                raid, content, inspected.takeIf { route != "Storage" }, ::inspectStorage,
                                onPerformance = { performance.value = it },
                                protection = protection.report.takeIf { protection.issue == null },
                                onProtectionIncident = { id -> open("$DRIVE_PROTECTION:$id") },
                                onOpenProtection = { open(DRIVE_PROTECTION) },
                                provision = provisionState, provisionAccount = provisionState.account,
                                refreshProvision = provisioning::refresh,
                                refreshing = storagePull != null, onRefresh = { refreshStorage() },
                                submitProvision = { plan ->
                                    provisioning.submit(plan).also { if (!it) provisioning.refresh() }
                                },
                                requestScrub = { array, cancel ->
                                    if (!provisioning.submitScrub(array, cancel)) provisioning.refresh()
                                },
                                requestDeletion = { review, name, confirmed ->
                                    provisioning.submitDeletion(review, name, confirmed).also { if (!it) provisioning.refresh() }
                                },
                                requestWipe = { drive, confirmation ->
                                    provisioning.submitWipe(drive, confirmation).also { if (!it) provisioning.refresh() }
                                })
                        }
                        route == "Network" || route.startsWith("metric:") -> ResourceScreen(raid, if (route == "Network") MonitorResource.Network else MonitorResource.valueOf(inspected),
                            prefs.range, network, { range -> model.display { it.copy(range = range) } },
                            { nic -> linkedNic = null; model.display { it.copy(nicId = nic) } }, content, cpu = cpu, memory = memory, paging = resourcePaging,
                            onTemperatureRetry = { metrics.refreshTemperature(resourcePaging.request); thermalRefresh++ })
                        certificatesRoute -> {
                            val pairing = connection.pairing
                            val permitted by rememberUpdatedState(allowTerminal)
                            val target = remember(pairing, auth.session.id, context) {
                                pairing.ssh?.let { ssh ->
                                    CertificateTarget(
                                        identity = "${pairing.address}|${pairing.fingerprint}|${ssh.username}",
                                        account = ssh.username,
                                        read = { id ->
                                            withContext(Dispatchers.IO) {
                                                SshConnectAttempt().use { attempt ->
                                                    JSONObject(certificateSsh.certificatesStatus(pairing, id, attempt) { permitted() })
                                                }
                                            }
                                        },
                                        submit = { request, password ->
                                            withContext(Dispatchers.IO) {
                                                SshConnectAttempt().use { attempt ->
                                                    JSONObject(certificateSsh.certificatesSubmit(pairing, request.id, request.action,
                                                        request.endpointId, attempt, { permitted() }) {
                                                        if (permitted()) runBlocking { password() } else null
                                                    })
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                            CertificateManagerScreen(content, target)
                        }
                        route == "Hardware" -> DemoHardwareScreen(model.demo, content, cpu.current, memory.current, raid)
                        route == "Logs" -> DemoJournalScreen(model.demo, content) { open("Storage logs") }
                        route == "Storage logs" -> StorageLogsScreen(provisionState, content) { provisioning.refresh() }
                        route == "Files" -> {
                            val pairing = connection.pairing
                            val unlocked by sftp.isUnlocked.collectAsStateWithLifecycle()
                            val client by sftp.client.collectAsStateWithLifecycle()
                            val error by sftp.error.collectAsStateWithLifecycle()
                            val allowed by rememberUpdatedState(allowTerminal)
                            LaunchedEffect(sftp, auth.session.id, pairing, unlocked) {
                                if (unlocked) sftp.bind(auth.session.id, pairing, { allowed() }) { metrics.storage.value }
                            }
                            val history = remember(context, pairing) {
                                LiveFilesHistory("sftp|${pairing.fingerprint}|${pairing.address}|${pairing.ssh?.username}",
                                    PreferencesFilesStore(context))
                            }
                            val active = client?.takeIf { it.sessionId == auth.session.id && it.pairing == pairing }
                            if (active != null) {
                                FilesScreen(active, history, profile.name, content,
                                    beginDocumentPicker = { sftp.beginDocumentPicker(active) },
                                    endDocumentPicker = { sftp.endDocumentPicker(active) })
                            } else {
                                Column(content.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    SectionTitle("Files")
                                    if (pairing.ssh == null) {
                                        Text("Configure SSH to browse this server over NetBird.")
                                        MotionOutlinedButton(onClick = { switchRoot(Destination.Terminal) }) { Text("Open SSH setup") }
                                    } else {
                                        Text(error ?: "Confirm your Android screen lock to unlock Files.")
                                        MotionOutlinedButton(onClick = unlockFiles) { Text("Unlock Files") }
                                        MotionTextButton(onClick = { switchRoot(Destination.Terminal) }) { Text("SSH connection settings") }
                                    }
                                }
                            }
                        }
                        route == "Backup" -> SystemBackupScreen(backup.ui, backupModel::refresh, backupModel::start,
                            onAttach = { open(BACKUP_SESSION) }, modifier = content,
                            onRepair = { switchRoot(Destination.Terminal) }, backupAccount = connection.pairing.ssh?.username,
                            onBackupPassword = backupModel::providePassword)
                        route == BACKUP_SESSION -> SystemUpdateTerminal(auth.session.id, connection.pairing, allowTerminal,
                            terminalImeVisible, ::back, content, backup = true)
                        route == "Updates" -> SystemUpdatesScreen(updates, updatesModel::refresh, updatesModel::start,
                            updatesModel::respond, { switchRoot(Destination.Terminal) }, { powerSheet = true }, content,
                            restorePointAvailable = backup.error == null && backup.report?.let {
                                it.configured && it.upgradeRestoreSupported
                            } == true, sshAccount = connection.pairing.ssh?.username,
                            onPassword = updatesModel::providePassword)
                        route == "Reference snapshot" -> ReferenceSnapshotScreen(state.snapshot, model::reload, content)
                    }
                }
                if (refreshTargets.isNotEmpty()) {
                    NexoraRefreshBox(refreshingPage || storagePull != null, ::refreshVisiblePage, content, content = page)
                } else page()
            }
        }
        }
        }
    }
    if (hostSheet && profile != null) NexoraBottomSheet(onDismissRequest = { hostSheet = false }) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("Server profile", style = MaterialTheme.typography.titleMedium); Text(connection.server?.hostname ?: "Unavailable", style = MaterialTheme.typography.headlineSmall)
            MetricLabel(connection.pairing.ip)
            MetricLabel("Signed in as ${auth.account.username}")
            MotionTextButton(onClick = { hostSheet = false; open("Account") }) { Text("Server connection") }
            MotionTextButton(onClick = { hostSheet = false; open("Hardware") }) { Text("Inspect host hardware") }
        }
    }
    if (powerSheet) LivePowerSheet(connection.server?.hostname ?: connection.server?.name ?: connection.pairing.address,
        powerPending, powerMessage, loadPower, requestPower, { powerSheet = false })
}
