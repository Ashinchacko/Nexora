package io.nexora.mock.apps.data

import io.nexora.mock.files.data.FileVolume
import io.nexora.mock.files.data.VirtualPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

interface AppsStoreActions {
    fun install(catalogId: String): AppsResult
    fun cancel(catalogId: String): AppsResult
    fun update(catalogId: String): AppsResult
    fun updateAll(): AppsResult
    fun remove(catalogId: String): AppsResult
    fun toggleHome(catalogId: String): AppsResult
    fun restart(catalogId: String): AppsResult
    fun saveWebApp(name: String, url: String, iconKey: String?, onHome: Boolean): AppsResult
    fun addLocalApp(name: String, iconKey: String?): AppsResult
    fun importLocalApp(metadata: LocalAppMetadata, name: String, iconKey: String?): AppsResult
}

// The job ID distinguishes marketplace installs and updates from the legacy 30s
// Podman workflow, including after a reload. No extra persisted schema is needed.
private const val STORE_INSTALL_JOB = "job-store-"
private const val STORE_UPDATE_JOB = "job-update-"
private const val STORE_DURATION = 20L
internal val AppJob.isUpdateJob get() = id.startsWith(STORE_UPDATE_JOB)
internal val AppJob.isStoreJob get() = isUpdateJob || id.startsWith(STORE_INSTALL_JOB)
internal val AppJob.storeProgress get() = if (stage == InstallStage.Completed) 100
    else ((elapsedSeconds.coerceIn(0, STORE_DURATION) * 100) / STORE_DURATION).toInt().coerceAtMost(99)

/** App-owned, profile-scoped simulation. advance() is driven by the shared clock, not by an Apps screen. */
class PersistentAppsRepository(private val profileId: String, private val store: AppsStore, private val volumes: () -> List<FileVolume> = { listOf(FileVolume("array-data", "Data", "/mnt/data", true, "Demo")) }, private val reservedPorts: () -> Set<Int> = { setOf(22, 80, 443) }) : AppsRepository, AppsStoreActions {
    private companion object { val lock = Any() }
    private var persisted: String? = null
    private fun restore(raw: String?): AppsState = raw?.let(AppsCodec::decode) ?: AppsSeed.state()
    private val mutable = MutableStateFlow(runCatching { require(profileId.length in 1..256); persisted = store.load(profileId); restore(persisted) }.getOrElse { AppsState(persistenceWarning = "Saved app state is unreadable; changes disabled") })
    override val state = mutable.asStateFlow()
    private fun refresh() { val raw = store.load(profileId); if (raw != persisted) { mutable.value = runCatching { restore(raw) }.getOrElse { AppsState(persistenceWarning = "Saved app state is unreadable; changes disabled") }; persisted = raw } }
    private fun transaction(block: (AppsState) -> Pair<AppsState, AppsResult>): AppsResult = synchronized(lock) {
        try { refresh(); val s = mutable.value; check(s.persistenceWarning == null) { s.persistenceWarning.orEmpty() }; val (next, result) = block(s)
            if (next != s) { val n = next.copy(revision = s.revision + 1); AppsCodec.validate(n); val raw = AppsCodec.encode(n); store.save(profileId, raw); persisted = raw; mutable.value = n }; result
        } catch (e: Exception) { AppsResult(false, e.message ?: "Could not save app simulation") }
    }
    private fun ok(id: String? = null) = AppsResult(true, "Simulation updated", id)
    private fun AppsState.log(id: String, message: String) = copy(logs = (logs + AppLog(now, id, "$message · simulated")).takeLast(256))
    private fun storageAvailable(a: ManagedApp): Boolean = a.kind == AppKind.AndroidApp || volumes().any { it.id == a.volumeId && it.available && VirtualPaths.contains(VirtualPaths.canonical(it.path), a.storagePath) && a.storagePath != it.path }
    private fun AppsState.forStoreId(id: String): ManagedApp? = app(id) ?: order.asSequence()
        .mapNotNull(::app).firstOrNull { it.catalogId == id }
    private fun AppsState.activeJob(catalogId: String): AppJob? = jobs.firstOrNull {
        it.active && app(it.appId)?.catalogId == catalogId
    }
    private fun AppsState.jobHistory(newCount: Int = 1): List<AppJob> {
        val limit = 64 - newCount - jobs.count { it.active }
        val keptTerminal = jobs.filterNot { it.active }.takeLast(limit.coerceAtLeast(0)).map { it.id }.toSet()
        return jobs.filter { it.active || it.id in keptTerminal }
    }
    private fun AppsState.without(a: ManagedApp) = copy(
        apps = apps - a, resources = resources.filterNot { it.appId == a.id },
        jobs = jobs.filterNot { it.appId == a.id }, order = order - a.id
    )
    private fun AppsState.overlaps(path: String) = apps.any {
        VirtualPaths.contains(it.storagePath, path) || VirtualPaths.contains(path, it.storagePath)
    }
    private fun AppsState.freePort(preferred: Int? = null): Int {
        val taken = reservedPorts() + apps.map { it.port }
        return preferred?.takeIf { it in 1..65535 && it !in taken }
            ?: (22000..65535).firstOrNull { it !in taken } ?: error("No free demo port")
    }
    private fun AppsState.defaultLocation(catalogId: String): Pair<String, String> {
        val volume = eligibleStorage(volumes()).firstOrNull()
        val root = VirtualPaths.canonical(volume?.path ?: "/mnt/data").trimEnd('/')
        // Suffix the app folder for normal collisions; use a sibling parent if an
        // advanced install owns the entire apps directory.
        val path = (1..33).asSequence().map {
            "$root/apps/$catalogId${if (it == 1) "" else "-$it"}"
        }.plus((2..34).asSequence().map { "$root/apps-$it/$catalogId" })
            .firstOrNull { !overlaps(it) } ?: error("No non-overlapping demo storage folder")
        return (volume?.id ?: "array-data") to path
    }
    private fun checkedName(name: String): String {
        require(name.isNotBlank() && name.length <= 80 && name.none { it.code < 32 }) { "Enter a valid app name" }
        return name.trim()
    }
    private fun checkedIcon(iconKey: String?): String? = iconKey?.takeIf { key -> validLocalIconKey(key) || AppsCatalog.entries.any { it.iconKey == key } }

    override fun install(catalogId: String) = transaction { s ->
        val catalog = AppsCatalog.find(catalogId) ?: error("App not found")
        if (s.activeJob(catalogId) != null) return@transaction s to AppsResult(false, "Already installing")
        val existing = s.forStoreId(catalogId)
        val prior = existing?.let { app -> s.jobs.lastOrNull { it.appId == app.id } }
        if (existing != null && prior?.isUpdateJob == true && prior.stage == InstallStage.Failed) {
            require(s.canQueueUpdate(existing)) { "No update available" }
            return@transaction queueUpdates(s, listOf(existing))
        }
        require(existing == null || prior?.stage in setOf(InstallStage.Failed, InstallStage.Cancelled)) { "Already installed" }
        val base = existing?.let { s.without(it) } ?: s
        require(base.apps.size < 32) { "Managed app limit reached" }
        val (volumeId, path) = base.defaultLocation(catalogId)
        val app = ManagedApp(
            id = "app-${base.nextId}", catalogId = catalogId, name = catalog.name,
            mode = if (AppMode.Podman in catalog.modes) AppMode.Podman else AppMode.Native,
            version = catalog.templateVersion ?: "demo-v1", port = base.freePort(catalog.defaultPort),
            volumeId = volumeId, storagePath = path, environment = environmentFor(catalogId),
            kind = catalog.kind, iconKey = catalog.iconKey
        )
        base.copy(apps = base.apps + app, order = base.order + app.id,
            jobs = base.jobHistory() + AppJob("$STORE_INSTALL_JOB${base.nextId}", app.id),
            nextId = base.nextId + 1).log(app.id, "Installation queued: ${app.version}") to ok(app.id)
    }

    override fun cancel(catalogId: String) = transaction { s ->
        val app = s.forStoreId(catalogId) ?: error("App not found")
        val job = s.jobs.firstOrNull { it.appId == app.id && it.active } ?: error("Active job not found")
        val next = if (job.isUpdateJob) s.cancelUpdate(job) else s.without(app)
        next.log(app.id, if (job.isUpdateJob) "Update cancelled" else "Installation cancelled") to ok(app.id)
    }

    private fun AppsState.canQueueUpdate(app: ManagedApp): Boolean = app.availableVersion != null &&
        app.status != AppStatus.Installing && activeJob(app.catalogId) == null &&
        jobs.lastOrNull { it.appId == app.id }.let { it == null || it.isUpdateJob || it.stage == InstallStage.Completed }

    private fun queueUpdates(s: AppsState, apps: List<ManagedApp>): Pair<AppsState, AppsResult> {
        require(apps.isNotEmpty()) { "No updates available" }
        val ids = apps.map { it.id }.toSet()
        val updated = apps.fold(s.copy(
            apps = s.apps.map { if (it.id in ids) it.copy(progress = 0) else it },
            jobs = s.jobHistory(apps.size) + apps.mapIndexed { i, app -> AppJob("$STORE_UPDATE_JOB${s.nextId + i}", app.id) },
            nextId = s.nextId + apps.size
        )) { state, app -> state.log(app.id, "Update queued: ${app.availableVersion}") }
        return updated to ok(apps.singleOrNull()?.id)
    }

    override fun update(catalogId: String) = transaction { s ->
        val app = s.forStoreId(catalogId) ?: error("App not found")
        require(s.canQueueUpdate(app)) { "No update available" }
        queueUpdates(s, listOf(app))
    }

    override fun updateAll() = transaction { s ->
        queueUpdates(s, s.order.mapNotNull(s::app).filter { s.canQueueUpdate(it) }.distinctBy { it.catalogId })
    }

    override fun remove(catalogId: String) = transaction { s ->
        val shortcut = s.shortcuts.firstOrNull { it.id == catalogId }
        if (shortcut != null) {
            s.copy(shortcuts = s.shortcuts - shortcut, order = s.order - shortcut.id) to ok()
        } else {
            val app = s.forStoreId(catalogId) ?: error("App not found")
            s.without(app).log(app.id, "App and resource references removed") to ok()
        }
    }

    override fun toggleHome(catalogId: String) = transaction { s ->
        val id = s.shortcuts.firstOrNull { it.id == catalogId }?.id
            ?: s.forStoreId(catalogId)?.id ?: error("App not found")
        s.toggledPin(id) to ok(id)
    }

    override fun restart(catalogId: String) = transaction { s ->
        val app = s.forStoreId(catalogId) ?: error("App not found")
        require(app.status == AppStatus.Running && app.kind in setOf(AppKind.ServerApp, AppKind.Podman)) { "Only running managed apps can restart" }
        applyAppAction(s, app.id, ResourceAction.Restart, "")
    }

    override fun saveWebApp(name: String, url: String, iconKey: String?, onHome: Boolean) = transaction { s ->
        val normalizedName = checkedName(name)
        val target = url.trim()
        require(validWebUrl(target)) { "Use an http(s) URL without embedded credentials" }
        require(s.shortcuts.size < 64) { "Shortcut limit reached" }
        val shortcut = AppShortcut("link-${s.nextId}", normalizedName, target, onHome, checkedIcon(iconKey))
        s.copy(shortcuts = s.shortcuts + shortcut, order = s.order + shortcut.id, nextId = s.nextId + 1) to ok(shortcut.id)
    }

    override fun addLocalApp(name: String, iconKey: String?) = AppsResult(false, "Select a supported local file first")

    override fun importLocalApp(metadata: LocalAppMetadata, name: String, iconKey: String?): AppsResult {
        val checked = io.nexora.mock.apps.launcher.validateLocalAppMetadata(metadata.fileName, metadata.sizeBytes,
            manifestBytes = metadata.manifestText?.toByteArray(Charsets.UTF_8))
        if (checked != metadata) return AppsResult(false, "Unsupported or invalid local file")
        if (metadata.type == LocalAppType.NexoraManifest) {
            val manifest = io.nexora.mock.apps.launcher.parseLocalManifest(metadata.manifestText!!.toByteArray(Charsets.UTF_8))
                ?: return AppsResult(false, "Invalid Nexora manifest")
            return runCatching { synchronized(lock) {
                refresh()
                if (mutable.value.apps.any { it.catalogId == manifest.catalogId }) AppsResult(false, "App already added")
                else install(InstallRequest(manifest.catalogId, manifest.mode, manifest.volumeId, manifest.storagePath,
                    manifest.port, manifest.version, name.ifBlank { manifest.name }))
            } }.getOrElse { AppsResult(false, "Could not load app simulation") }
        }
        return transaction { s ->
            val normalizedName = checkedName(name)
            require(s.apps.size < 32) { "Managed app limit reached" }
            require(s.apps.none { it.localMetadata == metadata }) { "Local file already added" }
            val catalogId = "local-${s.nextId}"
            val (volumeId, path) = s.defaultLocation(catalogId)
            val app = ManagedApp("app-${s.nextId}", catalogId, normalizedName, AppMode.Native, "demo-local", s.freePort(),
                volumeId, path, status = AppStatus.Stopped,
                kind = if (metadata.type == LocalAppType.AndroidApk) AppKind.AndroidApp else AppKind.ServerApp,
                iconKey = checkedIcon(iconKey), progress = 100, localMetadata = metadata)
            s.copy(apps = s.apps + app, order = s.order + app.id, nextId = s.nextId + 1)
                .log(app.id, "Local metadata added; no package installed") to ok(app.id)
        }
    }

    private fun environmentFor(catalogId: String) = if (catalogId == "immich") mapOf("DB_PASSWORD" to "••••••••") else emptyMap()
    private fun issues(r: InstallRequest, s: AppsState): List<String> = buildList {
        val c = AppsCatalog.find(r.catalogId)
        s.persistenceWarning?.let { add(it) }
        if (c == null || !c.installable) add("No supported versioned demo template")
        if (s.activeJob(r.catalogId) != null) add("Already installing")
        if (c != null && r.mode !in c.modes) add("Method is not supported by this demo template")
        if (c?.templateVersion != r.version) add("Select the exact supported demo template version")
        if (r.port !in 1..65535 || r.port in reservedPorts() || s.apps.any { it.port == r.port }) add("Host port is invalid or already reserved")
        val p = runCatching { VirtualPaths.canonical(r.storagePath) }.getOrNull()
        val v = volumes().find { it.id == r.volumeId && it.available }
        if (p == null || v == null || !VirtualPaths.contains(v.path, p) || p == v.path) add("Choose an application subfolder on an available mounted volume")
        if (p != null && s.apps.any { VirtualPaths.contains(it.storagePath, p) || VirtualPaths.contains(p, it.storagePath) }) add("Application storage folders must not overlap")
        if (r.name.length > 80 || r.name.any { it.code < 32 }) add("Invalid display name")
        if (s.apps.size >= 32) add("Managed app limit reached")
    }
    override fun validate(request: InstallRequest): List<String> = synchronized(lock) { refresh(); issues(request, mutable.value) }
    override fun install(request: InstallRequest) = transaction { s ->
        val errors = issues(request, s); require(errors.isEmpty()) { errors.joinToString("; ") }
        val c = AppsCatalog.find(request.catalogId)!!; val id = "app-${s.nextId}"
        val a = ManagedApp(id, c.id, request.name.ifBlank { c.name }, request.mode, request.version, request.port, request.volumeId, VirtualPaths.canonical(request.storagePath), environment = environmentFor(c.id), kind = c.kind, iconKey = c.iconKey)
        s.copy(apps = s.apps + a, jobs = s.jobHistory() + AppJob("job-${s.nextId}", id), order = s.order + id, nextId = s.nextId + 1).log(id, "Installation queued: ${c.templateVersion}") to ok(id)
    }
    override fun advance(seconds: Long) = transaction { initial ->
        require(seconds in 1..86400); var s = initial.copy(now = initial.now + seconds * 1000)
        for (j in initial.jobs.filter { it.active }) {
            val app = checkNotNull(s.app(j.appId))
            val duration = if (j.isStoreJob) STORE_DURATION else 30L
            val elapsed = (j.elapsedSeconds + seconds).coerceAtMost(duration)
            val storageReady = storageAvailable(app)
            val stage = when {
                !storageReady -> InstallStage.Failed
                elapsed == duration -> InstallStage.Completed
                j.isStoreJob -> when {
                    elapsed >= 18 -> InstallStage.HealthCheck
                    elapsed >= 11 -> InstallStage.CreatingResources
                    elapsed >= 3 -> InstallStage.PullingImages
                    else -> InstallStage.Validating
                }
                elapsed >= 25 -> InstallStage.HealthCheck
                elapsed >= 20 -> InstallStage.Starting
                elapsed >= 15 -> InstallStage.CreatingResources
                elapsed >= 10 -> if (app.mode == AppMode.Native) InstallStage.PreparingNativeService else InstallStage.PullingImages
                elapsed >= 5 -> InstallStage.PreparingStorage
                else -> InstallStage.Validating
            }
            val job = j.copy(stage = stage, elapsedSeconds = if (storageReady) elapsed else j.elapsedSeconds,
                error = if (storageReady) null else "Mounted storage became unavailable")
            val progress = if (j.isStoreJob) job.storeProgress else job.progressPercent
            val next = when {
                stage == InstallStage.Completed && j.isUpdateJob -> app.copy(version = checkNotNull(app.availableVersion), availableVersion = null, progress = 100,
                    status = if (app.status == AppStatus.Failed) AppStatus.Running else app.status)
                stage == InstallStage.Completed -> app.copy(status = AppStatus.Running, cpuPercent = 0.8, memoryBytes = 268435456, progress = 100)
                stage == InstallStage.Failed && !j.isUpdateJob -> app.copy(status = AppStatus.Failed, progress = progress)
                else -> app.copy(progress = progress)
            }
            s = s.copy(
                apps = s.apps.map { if (it.id == app.id) next else it },
                jobs = s.jobs.map { if (it.id == j.id) job else it },
                resources = if (stage == InstallStage.Completed && !j.isUpdateJob) {
                    s.resources.filterNot { it.appId == app.id } + AppsSeed.resources(next)
                } else if (stage == InstallStage.Completed && j.isUpdateJob) s.resources.map { resource ->
                    if (resource.appId == app.id && resource.kind in setOf(ResourceKind.Container, ResourceKind.Pod)) resource.copy(status = next.status) else resource
                } else s.resources
            )
            if (stage != j.stage) s = s.log(app.id, "${stage.name}${job.error?.let { ": $it" }.orEmpty()}")
        }
        // Running apps immediately reflect loss of their mounted data rather than displaying false health.
        s = s.copy(apps = s.apps.map { if (it.status == AppStatus.Running && !storageAvailable(it)) it.copy(status = AppStatus.Failed, cpuPercent = 0.0, memoryBytes = 0) else it })
        s = s.copy(resources = s.resources.map { r -> if (s.app(r.appId)?.status == AppStatus.Failed && r.kind in setOf(ResourceKind.Container, ResourceKind.Pod)) r.copy(status = AppStatus.Failed) else r })
        s to ok()
    }
    private fun targetStatus(current: AppStatus, action: ResourceAction): AppStatus = when(action) {
        ResourceAction.Start -> { require(current in setOf(AppStatus.Stopped, AppStatus.Failed)); AppStatus.Running }
        ResourceAction.Stop -> { require(current in setOf(AppStatus.Running, AppStatus.Paused, AppStatus.Failed)); AppStatus.Stopped }
        ResourceAction.Restart -> { require(current in setOf(AppStatus.Running, AppStatus.Stopped, AppStatus.Failed)); AppStatus.Running }
        ResourceAction.Pause -> { require(current == AppStatus.Running); AppStatus.Paused }
        ResourceAction.Resume -> { require(current == AppStatus.Paused); AppStatus.Running }
        ResourceAction.Remove -> error("Use removal confirmation")
    }
    override fun appAction(id: String, action: ResourceAction, confirmation: String) = transaction { s ->
        applyAppAction(s, id, action, confirmation)
    }
    private fun applyAppAction(s: AppsState, id: String, action: ResourceAction, confirmation: String): Pair<AppsState, AppsResult> {
        val a = s.app(id) ?: error("App not found"); require(s.jobs.none { it.appId == id && it.active }) { "Finish or cancel installation first" }
        return if (action == ResourceAction.Remove) {
            require(confirmation == "REMOVE ${a.name}") { "Enter REMOVE ${a.name}; this removes simulated app resources and app data references" }
            s.copy(apps = s.apps - a, resources = s.resources.filterNot { it.appId == id }, jobs = s.jobs.filterNot { it.appId == id }, order = s.order - id).log(id, "App and resource references removed") to ok()
        } else {
            require(a.mode != AppMode.Native || action !in setOf(ResourceAction.Pause, ResourceAction.Resume)) { "Pause/resume applies only to containers" }
            val status = targetStatus(a.status, action); if (status == AppStatus.Running) require(storageAvailable(a)) { "Mounted storage is unavailable" }
            if (action in setOf(ResourceAction.Start, ResourceAction.Restart, ResourceAction.Resume)) {
                require(s.jobs.filter { it.appId == id }.lastOrNull()?.stage.let { it == null || it == InstallStage.Completed }) { "Complete installation before starting the app" }
                require(a.mode == AppMode.Native || AppsSeed.resources(a).map { it.id }.toSet() == s.resources(id).map { it.id }.toSet()) { "Required template resources are missing; reinstall the demo" }
            }
            s.copy(apps = s.apps.map { if (it.id == id) it.copy(status = status, cpuPercent = if(status == AppStatus.Running) 0.8 else 0.0, memoryBytes = if(status == AppStatus.Running) 268435456 else 0) else it }, resources = s.resources.map { if (it.appId == id && it.kind in setOf(ResourceKind.Container, ResourceKind.Pod)) it.copy(status = status) else it }).log(id, action.name) to ok()
        }
    }
    override fun resourceAction(id: String, action: ResourceAction, confirmation: String) = transaction { s ->
        val r = s.resources.find { it.id == id } ?: error("Resource not found")
        require(s.jobs.none { it.appId == r.appId && it.active }) { "Installation is active" }
        if (action == ResourceAction.Remove) {
            require(confirmation == "REMOVE ${r.name}") { "Enter REMOVE ${r.name}" }
            require(s.resources.none { id in it.dependencies }) { "Resource is referenced by dependent resources" }
            require(r.status !in setOf(AppStatus.Running, AppStatus.Paused) || r.kind !in setOf(ResourceKind.Container, ResourceKind.Pod)) { "Stop resource before removal" }
            s.copy(resources = s.resources - r, apps = s.apps.map { if(it.id == r.appId && r.kind == ResourceKind.Container) it.copy(status = AppStatus.Failed) else it }).log(r.appId, "Removed ${r.name}") to ok()
        } else {
            require(r.kind in setOf(ResourceKind.Container, ResourceKind.Pod)) { "Lifecycle actions apply only to containers and pods" }
            require(s.resources.none { id in it.dependencies && it.status in setOf(AppStatus.Running, AppStatus.Paused) } || action !in setOf(ResourceAction.Stop, ResourceAction.Pause)) { "Stop dependents first" }
            val status = targetStatus(r.status, action)
            if (status == AppStatus.Running) { require(storageAvailable(s.app(r.appId)!!)); require(r.dependencies.all { d -> s.resources.find { it.id == d }?.let { it.kind !in setOf(ResourceKind.Container, ResourceKind.Pod) || it.status == AppStatus.Running } == true }) { "Required dependency is unavailable" } }
            val resources = s.resources.map { if(it.id == id) it.copy(status = status) else it }
            val appStatus = if(resources.filter { it.appId == r.appId && it.kind == ResourceKind.Container }.all { it.status == AppStatus.Running }) AppStatus.Running else if(status == AppStatus.Paused) AppStatus.Paused else AppStatus.Stopped
            s.copy(resources = resources, apps = s.apps.map { if(it.id == r.appId) it.copy(status = appStatus) else it }).log(r.appId, "${r.name}: $action") to ok()
        }
    }
    override fun saveShortcut(name: String, url: String, id: String?) = transaction { s ->
        require(name.isNotBlank() && name.length <= 80 && name.none { it.code < 32 }); require(validWebUrl(url)) { "Use an http(s) URL without embedded credentials" }
        val old = id?.let { key -> s.shortcuts.find { it.id == key } ?: error("Shortcut not found") }; require(old != null || s.shortcuts.size < 64)
        val key = old?.id ?: "link-${s.nextId}"; val shortcut = AppShortcut(key, name.trim(), url, old?.pinned ?: false, old?.iconKey)
        s.copy(shortcuts = s.shortcuts.filterNot { it.id == key } + shortcut, order = if(old == null) s.order + key else s.order, nextId = if(old == null) s.nextId + 1 else s.nextId) to ok(key)
    }
    override fun removeShortcut(id: String, confirmation: String) = transaction { s -> val a = s.shortcuts.find { it.id == id } ?: error("Shortcut not found"); require(confirmation == "REMOVE ${a.name}"); s.copy(shortcuts = s.shortcuts - a, order = s.order - id) to ok() }
    private fun AppsState.toggledPin(id: String) = copy(
        shortcuts = shortcuts.map { if (it.id == id) it.copy(pinned = !it.pinned) else it },
        apps = apps.map { if (it.id == id) it.copy(pinned = !it.pinned) else it }
    )
    override fun togglePin(id: String) = transaction { s -> require(id in s.order); s.toggledPin(id) to ok() }
    override fun reorder(ids: List<String>) = transaction { s -> require(ids.size == s.order.size && ids.toSet() == s.order.toSet()); s.copy(order = ids) to ok() }
    override fun cancelJob(id: String) = transaction { s ->
        val job = s.jobs.find { it.id == id && it.active } ?: error("Active job not found")
        val next = if (job.isUpdateJob) s.cancelUpdate(job) else s.copy(
            jobs = s.jobs.map { if (it.id == id) it.copy(stage = InstallStage.Cancelled) else it },
            apps = s.apps.map { if (it.id == job.appId) it.copy(status = AppStatus.Stopped) else it }
        )
        next.log(job.appId, if (job.isUpdateJob) "Update cancelled" else "Installation cancelled") to ok()
    }
    private fun AppsState.cancelUpdate(job: AppJob) = copy(
        jobs = jobs - job, apps = apps.map { if (it.id == job.appId) it.copy(progress = 100) else it }
    )
    override fun retryJob(id: String) = transaction { s ->
        val job = s.jobs.find { it.id == id && it.stage in setOf(InstallStage.Failed, InstallStage.Cancelled) } ?: error("Retryable job not found")
        val app = checkNotNull(s.app(job.appId))
        require(s.jobs.lastOrNull { it.appId == app.id } == job) { "A newer job exists" }
        require(storageAvailable(app)) { "Mounted storage is unavailable" }
        require(s.activeJob(app.catalogId) == null) { "Already installing" }
        require(!job.isUpdateJob || app.availableVersion != null) { "No update available" }
        s.copy(
            jobs = s.jobs.map { if (it.id == id) it.copy(stage = InstallStage.Validating, elapsedSeconds = 0, error = null) else it },
            apps = s.apps.map { if (it.id == app.id) it.copy(status = if (job.isUpdateJob) it.status else AppStatus.Installing, progress = 0) else it }
        ).log(app.id, if (job.isUpdateJob) "Update retried" else "Installation retried") to ok()
    }
}
