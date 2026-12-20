package io.nexora.mock

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import io.nexora.mock.backup.BackupState
import io.nexora.mock.backup.SystemBackupModel
import io.nexora.mock.backup.SystemBackupScreen
import io.nexora.mock.terminal.SshTerminalModel
import io.nexora.mock.terminal.SshTerminalScreen
import io.nexora.mock.auth.admin.AccountScreen
import io.nexora.mock.auth.admin.AdministrationScreen
import io.nexora.mock.apps.data.*
import kotlinx.coroutines.launch
import io.nexora.mock.apps.launcher.safeWebUrl
import io.nexora.mock.apps.store.*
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
import io.nexora.mock.notifications.ui.NotificationSettingsScreen
import io.nexora.mock.notifications.ui.NotificationsScreen
import io.nexora.mock.notifications.ui.TestNotificationScreen
import io.nexora.mock.settings.*
import io.nexora.mock.system.LiveServicesScreen
import io.nexora.mock.updates.SystemUpdateTerminal
import io.nexora.mock.updates.SystemUpdatesModel
import io.nexora.mock.updates.SystemUpdatesScreen
import io.nexora.mock.updates.SystemUpdatesState
import io.nexora.mock.updates.UpdateJobStatus
import io.nexora.mock.raid.ui.RaidStorageScreen
import io.nexora.mock.raid.provision.StorageProvisioning
import io.nexora.mock.widgets.WidgetRefresh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val WordmarkFont = FontFamily(Font(R.font.nexora_matrix))

internal enum class Destination(val glyph: DashGlyph?) {
    Home(null), Apps(DashGlyph.Apps), System(DashGlyph.Services), Files(DashGlyph.Files), Terminal(DashGlyph.Terminal)
}

/** Migrate saved navigation from the older drill-down without stranding Back on an obsolete item. */
internal fun restoreRoutes(stack: List<String>, drives: Set<String>, arrays: Set<String> = emptySet(), aliases: Map<String, String> = emptyMap()): ArrayList<String> {
    val routes = arrayListOf<String>()
    for (old in stack) {
        val route = when {
            old == "More" -> "Settings"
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
private val sections = listOf("Services", "Storage", "Processes", "Network", "Hardware", "Administration")
private const val FAILED = "Failed services"
private const val NOTIFICATIONS = "Notifications"
private const val NOTIFICATION_SETTINGS = "Notification Settings"
private const val NOTIFICATION_PERMISSION = "Notification permission"
private const val TEST_NOTIFICATION = "Test Notification"
private const val UPDATE_SESSION = "Update session"
private const val BACKUP_SESSION = "Snapshot operation"
private const val STORAGE_AUTHORIZATION = "Authorize storage"
private val notificationRoutes = setOf(NOTIFICATIONS, NOTIFICATION_SETTINGS, NOTIFICATION_PERMISSION, TEST_NOTIFICATION)
private fun rootFor(route: String) = when {
    route in sections || route == "Logs" || route == FAILED || route == STORAGE_AUTHORIZATION || route.startsWith("unit:") ||
        route.startsWith("drive:") || route.startsWith("array:") -> Destination.System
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
) {
    val state by model.state.collectAsStateWithLifecycle()
    val alerts by notifications.state.collectAsStateWithLifecycle()
    val demo by model.demo.state.collectAsStateWithLifecycle()
    val prefs = state.display
    val profile = state.profile?.copy(name = connection.server?.name ?: "Nexora server", address = connection.pairing.address)
    val holder = rememberSaveableStateHolder()
    val tabHolder = rememberSaveableStateHolder()
    val haptic = rememberNexoraHaptics()
    val shellMotion = LocalNexoraMotionEnabled.current
    var routeDirection by remember { mutableIntStateOf(1) }
    var appsDirection by remember { mutableIntStateOf(1) }
    var tabDirection by remember { mutableIntStateOf(1) }
    var systemSection by rememberSaveable(profile?.id) { mutableStateOf("Services") }
    var stack by rememberSaveable { mutableStateOf(arrayListOf("Home")) }
    val storage = key(profile?.id) {
        val loaded by produceState<ProfileStorage?>(null, model, profile?.id) { value = profile?.let { model.storageFor(it.id) } }
        loaded
    }
    val metrics = remember(model.metrics, auth.session.id, connection.pairing) {
        model.metrics.forSession(auth.session.id, connection.pairing)
    }
    val raid by metrics.storage.collectAsStateWithLifecycle()
    val appState = storage?.apps?.state?.collectAsStateWithLifecycle()?.value
    val scope = rememberCoroutineScope()
    val projection = remember(storage, model.demo) { storage?.let { AppsDemoProjection(model.demo, it.apps, scope) } }
    val projected = projection?.state?.collectAsStateWithLifecycle()?.value ?: demo
    val context = LocalContext.current
    val permissionPrefs = remember(context) { context.getSharedPreferences("nexora_notification_permission", Context.MODE_PRIVATE) }
    var requestedPermission by rememberSaveable { mutableStateOf(permissionPrefs.getBoolean("requested", false)) }
    var pendingTestProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var linkedNic by rememberSaveable { mutableStateOf<String?>(null) }
    var appTab by rememberSaveable(profile?.id) { mutableIntStateOf(0) }
    var category by rememberSaveable(profile?.id) { mutableStateOf<AppCategory?>(null) }
    var allApps by rememberSaveable(profile?.id) { mutableStateOf(false) }
    var detailId by rememberSaveable(profile?.id) { mutableStateOf<String?>(null) }
    var installingId by rememberSaveable(profile?.id) { mutableStateOf<String?>(null) }
    var addScreen by rememberSaveable(profile?.id) { mutableStateOf<AddAppChoice?>(null) }
    var addSheet by rememberSaveable(profile?.id) { mutableStateOf(false) }
    var pickedMetadata by remember(profile?.id) { mutableStateOf<LocalAppMetadata?>(null) }
    var pickerError by remember(profile?.id) { mutableStateOf<String?>(null) }
    var pickerBusy by remember(profile?.id) { mutableStateOf(false) }
    var pickedIcon by remember(profile?.id) { mutableStateOf<String?>(null) }
    val profileHash = remember(profile?.id) { profile?.id?.let(::appIconProfileHash) }
    var query by rememberSaveable(profile?.id) { mutableStateOf("") }
    var managedId by remember(profile?.id) { mutableStateOf<String?>(null) }
    var removeId by rememberSaveable(profile?.id) { mutableStateOf<String?>(null) }
    var appMessage by remember { mutableStateOf("") }
    val appSnackbar = remember(profile?.id) { SnackbarHostState() }
    var pendingInstalls by rememberSaveable(profile?.id) { mutableStateOf(arrayListOf<String>()) }
    val restored = remember(stack, raid.devices, raid.loading, raid.error) {
        // Preserve a pending route until the authenticated inventory is available.
        if (raid.loading || raid.error != null) stack else restoreRoutes(stack,
            raid.devices.filter { it.raid == null }.mapTo(mutableSetOf()) { it.id },
            raid.devices.filter { it.raid != null }.mapTo(mutableSetOf()) { it.id })
    }
    LaunchedEffect(restored) { if (stack != restored) stack = restored }
    val route = restored.last()
    val cpuDetail = route == "metric:Cpu" || route == "metric:Temperature"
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val storageAccess by rememberUpdatedState(allowTerminal)
    val provisioning = remember(auth.session.id, connection.pairing, scope, lifecycle) {
        StorageProvisioning(context, scope, connection.pairing) {
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && storageAccess()
        }
    }
    val provisionState by provisioning.state.collectAsStateWithLifecycle()
    val provisionVisible = route == "Storage" || route == STORAGE_AUTHORIZATION ||
        route.startsWith("drive:") || route.startsWith("array:")
    LaunchedEffect(provisioning, lifecycle, provisionVisible) {
        if (provisionVisible) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { provisioning.observe() }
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
            if (job.isDeletion) continue
            val type = when (job.status) {
                "succeeded" -> ServerEventType.STORAGE_PROVISIONED
                "failed", "partial", "interrupted" -> if (job.stage == "snapshot") ServerEventType.BACKUP_FAILED
                    else ServerEventType.STORAGE_PROVISION_FAILED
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
    val processesRoute = route == "Processes"
    val services by metrics.services.collectAsStateWithLifecycle()
    val processes by metrics.processes.collectAsStateWithLifecycle()
    if (servicesRoute) {
        LaunchedEffect(metrics, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { metrics.observeServices() }
        }
    }
    if (processesRoute) {
        LaunchedEffect(metrics, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { metrics.observeProcesses() }
        }
    }
    val storageRoute = route == "Storage" || route.startsWith("drive:") || route.startsWith("array:")
    val performance = rememberSaveable(route) { mutableStateOf<String?>(null) }
    if (storageRoute || route == "Home" || route == "Hardware" || route == "metric:Temperature" || route == "Files") {
        val selection by rememberUpdatedState(performance.value)
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeStorage(snapshotFlow { selection })
            }
        }
    }
    val network by metrics.network.collectAsStateWithLifecycle()
    val networkDetail = route == "Network" || route == "metric:Network"
    if (route == "Home" || networkDetail) {
        val range = if (networkDetail) prefs.range else MonitorRange.FifteenMinutes
        val request by rememberUpdatedState(range to (linkedNic ?: prefs.nicId))
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeNetwork(snapshotFlow { request })
            }
        }
    }
    if (cpuRange != null || route == "Hardware") {
        val visibleRequest by rememberUpdatedState(cpuRange to if (route == "metric:Temperature") 9_000L else 3_000L)
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeCpu(snapshotFlow { visibleRequest })
            }
        }
    }
    if (memoryRange != null || route == "Hardware") {
        val visibleRange by rememberUpdatedState(memoryRange)
        LaunchedEffect(metrics, lifecycle, auth.session.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                metrics.observeMemory(snapshotFlow { visibleRange })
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
            "raid" -> listOfNotNull("Storage", link.resourceId?.let { "array:$it" })
            "services" -> listOf("Services")
            "service" -> listOfNotNull("Services", link.resourceId?.let { "unit:$it" })
            "podman", "apps", "app-updates" -> {
                switchRoot(Destination.Apps)
                // Explicit shortcuts open their target tab. Ordinary tab switches keep the current Apps page.
                category = null
                allApps = false
                detailId = null
                installingId = null
                addScreen = null
                addSheet = false
                pickedMetadata = null
                pickerError = null
                pickedIcon = null
                removeId = null
                appTab = when (link.destination) { "podman" -> 3; "app-updates" -> 2; else -> 0 }
                listOf("Apps")
            }
            "devices" -> listOf("Hardware")
            "logs" -> listOf("Logs")
            "updates" -> listOf("Updates")
            "backup" -> listOf("Backup")
            "notifications" -> listOf(NOTIFICATIONS)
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
    val terminalInsetsRoute = route == "Terminal" || route == UPDATE_SESSION || route == BACKUP_SESSION ||
        route == STORAGE_AUTHORIZATION
    val terminalImeVisible = terminalInsetsRoute && WindowInsets.isImeVisible
    PredictiveBackHandler(enabled = stack.size > 1 && profile != null && !terminalImeVisible) { events ->
        previewBack(events, ::back)
    }
    val appsNested = route == "Apps" && profile != null &&
        (installingId != null || detailId != null || category != null || allApps || addScreen != null)
    fun backInApps() {
        appsDirection = -1
        when {
            installingId != null -> installingId = null
            detailId != null -> detailId = null
            category != null -> category = null
            allApps -> allApps = false
            addScreen != null -> { addScreen = null; pickedMetadata = null; pickerError = null; pickedIcon = null }
        }
    }
    PredictiveBackHandler(enabled = appsNested) { events -> previewBack(events, ::backInApps) }
    val isSection = route in sections || route == FAILED
    val isRoot = route in listOf("Home", "Apps", "Files", "Terminal") || isSection
    val inspected = route.substringAfter(':')
    val title = when {
        route.startsWith("drive:") -> raid.devices.find { it.id == inspected }?.let { it.model.ifBlank { it.name } } ?: "Drive"
        route.startsWith("array:") -> raid.devices.find { it.id == inspected }?.name ?: "RAID array"
        route.startsWith("unit:") -> inspected
        route.startsWith("metric:") -> MonitorResource.valueOf(inspected).title
        else -> route
    }
    val action: (HomeAction) -> Unit = { event -> when (event) {
        HomeAction.Host -> hostSheet = true
        HomeAction.Power -> powerSheet = true
        HomeAction.Files -> switchRoot(Destination.Files)
        HomeAction.FailedServices -> { holder.removeState("${profile?.id}:$FAILED"); open(FAILED) }
        else -> open(event.name)
    } }
    LaunchedEffect(appState, pendingInstalls) {
        // Actions publish before lifecycle collection may recompose; never finish against a stale snapshot.
        val snapshot = storage?.apps?.state?.value ?: appState ?: return@LaunchedEffect
        val activeIds = StoreProjection.list(snapshot).filter { it.state in setOf(
            StoreState.Preparing, StoreState.Downloading, StoreState.Installing,
            StoreState.FinishingSetup, StoreState.Updating) }.map { it.catalogId }
        val trackedIds = (pendingInstalls + activeIds).distinct()
        val tracked = trackedIds.associateWith { StoreProjection.one(snapshot, it) }
        val finished = tracked.filterValues { app ->
            app == null || app.state in setOf(StoreState.Installed, StoreState.UpdateAvailable, StoreState.Available, StoreState.Failed)
        }
        val pending = ArrayList(trackedIds - finished.keys)
        if (pendingInstalls != pending) pendingInstalls = pending
        if (installingId in finished.keys) {
            appsDirection = -1
            installingId = null
        }
        val completed = finished.values.filterNotNull().filter { it.state == StoreState.Installed }
        if (completed.isNotEmpty()) haptic(HapticFeedbackType.Confirm)
        val failed = finished.values.firstOrNull { it?.state == StoreState.Failed }
        when {
            completed.size == 1 -> appMessage = "${completed.single().name} is ready."
            completed.size > 1 -> appMessage = "${completed.size} apps are ready."
            failed != null -> appMessage = "${failed.name} could not finish. Open Apps to retry."
        }
    }
    LaunchedEffect(appMessage) {
        if (appMessage.isNotBlank()) {
            appSnackbar.showSnackbar(appMessage)
            appMessage = ""
        }
    }
    CompositionLocalProvider(LocalAppIconProfileHash provides profileHash) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(appSnackbar) },
        topBar = {
            Column {
            if (appsNested || route in notificationRoutes) Spacer(Modifier.statusBarsPadding())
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
                        val unread = alerts.history.any { !it.read }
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
            if (!terminalInsetsRoute && route != "Updates" && route != "Backup" && route != "Files" && !cpuDetail && !memoryDetail && !networkDetail &&
                !storageRoute && !servicesRoute && !processesRoute) Text(
                if (route == "Home" || route == "Hardware") "Live resources · Management in preview" else "Preview data",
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
                when {
                    route == "Home" -> HomeScreen(projected, connection, network, prefs.storageId,
                        { id -> model.display { it.copy(storageId = id) } }, { open("metric:${it.name}") }, action, content, raid, ::inspectStorage,
                        cpu = cpu, memory = memory, systemUpdates = updates,
                        backupAlert = backup.report?.alert?.let { if (backup.error != null) "$it · Stale" else it })
                    route == "Apps" -> if (storage != null && appState != null) {
                        val actions: AppsStoreActions = storage.apps as AppsStoreActions
                        val rows = remember(appState) { StoreProjection.list(appState) }
                        val catalogRows = remember(rows) { rows.filter { AppsCatalog.find(it.catalogId) != null } }
                        fun appFor(id: String?) = id?.let { key -> rows.firstOrNull { it.catalogId == key || it.installedId == key } }
                        val installingApp = appFor(installingId)
                        val detailApp = appFor(detailId)
                        val displayedCategory = category
                        val appsScene = when {
                            installingApp != null -> "installation:${installingApp.catalogId}"
                            detailApp != null -> "detail:${detailApp.catalogId}"
                            displayedCategory != null -> "category:${displayedCategory.name}"
                            allApps -> "catalog"
                            addScreen != null -> "add:$addScreen"
                            else -> "tabs"
                        }
                        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                            if (uri != null && addScreen == AddAppChoice.LocalApp) {
                                pickedMetadata = null; pickerError = null; pickerBusy = true
                                scope.launch {
                                    val result = readPickedApp(context, uri)
                                    if (addScreen == AddAppChoice.LocalApp) {
                                        pickedMetadata = result
                                        pickerError = if (result == null) "Unsupported or invalid file. Choose an APK, Arch package, or compatible demo manifest." else null
                                    }
                                    pickerBusy = false
                                }
                            }
                        }
                        val iconPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                            val hash = profileHash
                            val form = addScreen
                            if (uri != null && hash != null && form != null) scope.launch {
                                val icon = copyPickedAppIcon(context, uri, hash)
                                if (addScreen == form) {
                                    if (icon != null) pickedIcon = icon else appMessage = "Choose a raster image up to 2 MB and 4096 pixels."
                                }
                            }
                        }
                        fun launchApp(id: String) { appFor(id)?.let { app ->
                            if (app.kind == AppKind.WebShortcut && safeWebUrl(app.website)) {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(app.website)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                                    .onFailure { appMessage = "No browser is available." }
                            } else appMessage = "${app.name} is a preview app and cannot be launched."
                        } }
                        fun openWebsite(url: String) {
                            if (!safeWebUrl(url)) {
                                appMessage = "This app does not have a valid website."
                            } else {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                                }.onFailure { appMessage = "No browser is available." }
                            }
                        }
                        fun openApp(app: StoreApp) {
                            if (app.kind == AppKind.WebShortcut) openWebsite(app.website)
                            else appMessage = "${app.name} is a preview app and cannot be launched."
                        }
                        fun showApp(id: String) {
                            appsDirection = 1
                            val app = appFor(id)
                            if (app?.state in setOf(StoreState.Preparing, StoreState.Downloading, StoreState.Installing, StoreState.FinishingSetup, StoreState.Updating)) installingId = id
                            else detailId = id
                        }
                        fun updateApp(id: String) {
                            appsDirection = 1
                            val result = actions.update(id)
                            if (result.success) {
                                pendingInstalls = ArrayList((pendingInstalls + id).distinct())
                                installingId = id
                            } else appMessage = result.message
                        }
                        fun installApp(id: String) {
                            appsDirection = 1
                            if (appFor(id)?.state == StoreState.UpdateAvailable) {
                                updateApp(id)
                            } else {
                                val result = actions.install(id)
                                if (result.success) {
                                    pendingInstalls = ArrayList((pendingInstalls + id).distinct())
                                    installingId = id
                                } else appMessage = result.message
                            }
                        }
                        fun cancelInstall(id: String) {
                            val result = actions.cancel(id)
                            if (result.success) {
                                pendingInstalls = ArrayList(pendingInstalls - id)
                                installingId = null
                                appMessage = "Operation canceled."
                            } else appMessage = result.message
                        }
                        LaunchedEffect(detailId, detailApp) {
                            if (detailId != null && detailApp == null) detailId = null
                        }
                        MotionDestination(appsScene, appsDirection, content, NexoraMotion.Smooth) {
                            tabHolder.SaveableStateProvider("${profile.id}:Apps:$appsScene") {
                            when {
                                installingApp != null -> InstallationScreen(installingApp, ::backInApps,
                                    { cancelInstall(installingApp.catalogId) }, content)
                                detailApp != null -> AppDetailScreen(
                                    app = detailApp,
                                    onBack = ::backInApps,
                                    onInstall = { installApp(detailApp.catalogId) },
                                    onOpen = { openApp(detailApp) },
                                    onManage = { managedId = detailApp.catalogId },
                                    onWishlist = {},
                                    onOpenWebsite = { openWebsite(detailApp.website) },
                                    modifier = content,
                                )
                                displayedCategory != null -> CategoryScreen(
                                    displayedCategory, catalogRows.filter { it.category == displayedCategory }, ::backInApps,
                                    { showApp(it) }, ::installApp, content, onLaunch = ::launchApp)
                                allApps -> Column(content) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        MotionTextButton(onClick = ::backInApps) { Text("Back") }
                                        Text("All apps", style = MaterialTheme.typography.titleLarge)
                                    }
                                    LazyColumn(contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        browseAppItems(catalogRows, { showApp(it) }, ::installApp, ::launchApp)
                                    }
                                }
                                addScreen == AddAppChoice.WebApp -> AddWebAppScreen(::backInApps, { name, url, iconKey ->
                                    val result = actions.saveWebApp(name, url, iconKey, onHome = false)
                                    appMessage = if (result.success) "$name added." else result.message
                                    if (result.success) backInApps()
                                }, content, onPickIcon = { iconPicker.launch("image/*") }, selectedIconKey = pickedIcon)
                                addScreen == AddAppChoice.LocalApp -> AddLocalAppScreen(
                                    onBack = ::backInApps,
                                    // Providers may label Arch packages as generic binary data; validation is strict.
                                    onPickFile = { if (!pickerBusy) picker.launch(arrayOf("*/*")) },
                                    pickedName = pickedMetadata?.fileName,
                                    onAdd = { name, iconKey ->
                                        val result = pickedMetadata?.let { storage.apps.importLocalApp(it, name, iconKey) }
                                            ?: AppsResult(false, "Choose a supported file first.")
                                        appMessage = if (result.success) "$name added." else "This file is incompatible or conflicts with an existing app. Choose another file."
                                        if (result.success) {
                                            backInApps()
                                            val imported = result.id?.let { StoreProjection.one(storage.apps.state.value, it) }
                                            if (imported?.installedId == null && imported != null) {
                                                pendingInstalls = ArrayList((pendingInstalls + imported.catalogId).distinct())
                                                installingId = imported.catalogId
                                            }
                                        }
                                    },
                                    modifier = content,
                                    pickedType = pickedMetadata?.type?.let { when (it.name) {
                                        "AndroidApk" -> "Android app (simulated)"
                                        "ArchPackage" -> "Arch package (simulated)"
                                        else -> "Nexora demo manifest"
                                    } },
                                    validationError = if (pickerBusy) "Reading file…" else pickerError,
                                    onPickIcon = { iconPicker.launch("image/*") }, selectedIconKey = pickedIcon,
                                )
                                else -> Column(content) {
                                    Text(
                                        "Apps", modifier = Modifier.padding(start = 14.dp, top = 4.dp, bottom = 8.dp),
                                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                                    )
                                    NexoraSegments(
                                        listOf("Installed", "Discover", "Updates", "Podman"), appTab, {
                                            tabDirection = it.compareTo(appTab)
                                            appTab = it
                                        },
                                        Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                                    )
                                    MotionDestination(appTab, tabDirection, Modifier.weight(1f).fillMaxWidth()) {
                                    tabHolder.SaveableStateProvider("${profile.id}:Apps:tab:$appTab") {
                                    val tabContent = Modifier.fillMaxSize()
                                    when (appTab) {
                                        0 -> InstalledScreen(StoreProjection.installed(appState), ::launchApp, { managedId = it }, { addSheet = true }, tabContent, onDetails = { showApp(it) })
                                        1 -> DiscoverScreen(catalogRows, query, { query = it }, { appsDirection = 1; category = it }, { appsDirection = 1; allApps = true }, { showApp(it) }, ::installApp, tabContent, onLaunch = ::launchApp)
                                        2 -> UpdatesScreen(StoreProjection.updates(appState), ::updateApp, {
                                            val result = actions.updateAll()
                                            if (result.success) {
                                                appsDirection = 1
                                                val ids = StoreProjection.updates(storage.apps.state.value).filter { it.state == StoreState.Updating }.map { it.catalogId }
                                                pendingInstalls = ArrayList((pendingInstalls + ids).distinct())
                                                installingId = ids.firstOrNull()
                                            } else appMessage = result.message
                                        }, tabContent, recentlyUpdated = StoreProjection.recentlyUpdated(appState))
                                        3 -> PodmanScreen(storage.apps, tabContent) { appMessage = it }
                                    }
                                    }
                                    }
                                }
                            }
                            }
                        }
                        if (addSheet) AddAppSheet(onDismiss = { addSheet = false }, onChoose = { choice ->
                            appsDirection = 1
                            addSheet = false
                            when (choice) {
                                AddAppChoice.Browse -> { query = ""; appTab = 1 }
                                AddAppChoice.WebApp, AddAppChoice.LocalApp -> addScreen = choice
                            }
                        })
                        appFor(managedId)?.let { app ->
                            AppManagementSheet(app, onDismiss = { managedId = null }, onAction = { selection ->
                                managedId = null
                                when (selection) {
                                    ManageAction.Open -> openApp(app)
                                    ManageAction.Info -> detailId = app.catalogId
                                    ManageAction.Update -> updateApp(app.catalogId)
                                    ManageAction.Restart -> {
                                        val result = actions.restart(app.catalogId)
                                        appMessage = if (result.success) "${app.name} restarted." else result.message
                                    }
                                    ManageAction.Remove -> removeId = app.catalogId
                                }
                            })
                        }
                        appFor(removeId)?.let { app ->
                            AppRemovalDialog(app, onDismiss = { removeId = null }, onConfirm = {
                                val result = actions.remove(app.catalogId)
                                appMessage = if (result.success) "${app.name} removed." else result.message
                                if (result.success) {
                                    removeId = null
                                    if (detailId == app.catalogId && appTab == 0) detailId = null
                                }
                            })
                        }
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    route == "Terminal" -> SshTerminalScreen(terminal, connection, auth.session.id, allowTerminal,
                        saveSshTarget = saveSshTarget, keyboardVisible = terminalImeVisible, modifier = content)
                    route == "Settings" -> SettingsScreen(profile, prefs.theme, { theme -> model.display { it.copy(theme = theme) } }, ::open, { powerSheet = true }, content)
                    route == "Account" || route == "Edit profile" -> AccountScreen(auth, connection, onReconnect, onSignOut, onChangeServer, onForgetServer, content)
                    route == "Administration" -> AdministrationScreen(auth, content)
                    route == NOTIFICATIONS -> NotificationsScreen(
                        alerts, ::back, { open(NOTIFICATION_SETTINGS) },
                        { id -> persistSetting { notifications.markRead(id) } },
                        { persistSetting(notifications::markAllRead) },
                        { persistSetting(notifications::clearHistory) },
                        { event -> followLink(NexoraLinks.eventLink(event), replace = false) }
                    )
                    route == NOTIFICATION_SETTINGS -> NotificationSettingsScreen(
                        alerts, ::back,
                        { enabled -> persistSetting { notifications.setEnabled(enabled) } },
                        { category, enabled -> persistSetting { notifications.setCategoryEnabled(category, enabled) } },
                        ::openAndroidNotificationSettings,
                        onEnablePermission = if (!hasPermission() && !requestedPermission) {
                            { pendingTestProfile = null; open(NOTIFICATION_PERMISSION) }
                        } else null,
                        onTest = if (development) { { open(TEST_NOTIFICATION) } } else null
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
                    route == "Storage" || route.startsWith("drive:") || route.startsWith("array:") -> RaidStorageScreen(
                        raid, content, inspected.takeIf { route != "Storage" }, ::inspectStorage,
                        onPerformance = { performance.value = it },
                        provision = provisionState, provisionAccount = provisionState.account,
                        refreshProvision = provisioning::refresh,
                        submitProvision = { plan ->
                            if (provisioning.submit(plan)) open(STORAGE_AUTHORIZATION) else provisioning.refresh()
                        },
                        openProvisionAuthorization = {
                            if (provisioning.payload() != null) open(STORAGE_AUTHORIZATION) else provisioning.discard()
                        },
                        discardProvisionAuthorization = provisioning::discard,
                        requestScrub = { array, cancel ->
                            if (provisioning.submitScrub(array, cancel)) open(STORAGE_AUTHORIZATION) else provisioning.refresh()
                        },
                        requestDeletion = { review, name, confirmed ->
                            if (provisioning.submitDeletion(review, name, confirmed)) {
                                open(STORAGE_AUTHORIZATION)
                                true
                            } else {
                                provisioning.refresh()
                                false
                            }
                        })
                    route == STORAGE_AUTHORIZATION -> {
                        val payload = provisioning.payload()
                        if (payload != null) {
                            SystemUpdateTerminal(auth.session.id, connection.pairing, allowTerminal,
                                terminalImeVisible, ::back, content, storageAuthorization = payload)
                        } else {
                            Column(content.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MetricLabel("Return to Storage to check the server’s recorded job.")
                                MotionTextButton(onClick = ::back) { Text("Back to Storage") }
                            }
                        }
                    }
                    route == "Network" || route.startsWith("metric:") -> ResourceScreen(raid, if (route == "Network") MonitorResource.Network else MonitorResource.valueOf(inspected),
                        prefs.range, network, { range -> model.display { it.copy(range = range) } },
                        { nic -> linkedNic = null; model.display { it.copy(nicId = nic) } }, content, cpu = cpu, memory = memory)
                    processesRoute -> LiveProcessesScreen(processes, content)
                    route == "Hardware" -> DemoHardwareScreen(model.demo, content, cpu.current, memory.current, raid)
                    route == "Logs" -> DemoJournalScreen(model.demo, content)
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
                            FilesScreen(active, history, profile.name, content)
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
                        { open(UPDATE_SESSION) }, { switchRoot(Destination.Terminal) }, { powerSheet = true }, content,
                        restorePointAvailable = backup.error == null && backup.report?.let {
                            it.configured && it.upgradeRestoreSupported
                        } == true)
                    route == UPDATE_SESSION -> SystemUpdateTerminal(auth.session.id, connection.pairing, allowTerminal,
                        terminalImeVisible, ::back, content)
                    route == "Reference snapshot" -> ReferenceSnapshotScreen(state.snapshot, model::reload, content)
                }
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
}
