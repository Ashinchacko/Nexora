package io.nexora.mock.apps.store

import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.AppJob
import io.nexora.mock.apps.data.AppKind
import io.nexora.mock.apps.data.AppShortcut
import io.nexora.mock.apps.data.AppStatus
import io.nexora.mock.apps.data.AppsCatalog
import io.nexora.mock.apps.data.AppsState
import io.nexora.mock.apps.data.CatalogApp
import io.nexora.mock.apps.data.InstallStage
import io.nexora.mock.apps.data.ManagedApp
import io.nexora.mock.apps.data.StoreStage
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.apps.data.isStoreJob
import io.nexora.mock.apps.data.isUpdateJob
import io.nexora.mock.apps.data.storeProgress

/** Store-facing metadata and lifecycle, independent of advanced management. */
data class StoreApp(
    val catalogId: String, val name: String, val summary: String, val description: String,
    val category: AppCategory, val iconKey: String, val website: String, val license: String,
    val kind: AppKind, val state: StoreState, val progress: Int,
    val stage: StoreStage?, val version: String?, val availableVersion: String?,
    val onHome: Boolean, val installedId: String?, val removable: Boolean,
    // Advisory UI gating only; the repository's restart() validates the current state.
    val canRestart: Boolean = false
)

/** Pure mapping; the store UI only consumes StoreApp. */
object StoreProjection {
    fun list(state: AppsState): List<StoreApp> {
        val apps = state.apps.associateBy(ManagedApp::id)
        val shortcuts = state.shortcuts.associateBy(AppShortcut::id)
        val jobs = state.jobs.groupBy(AppJob::appId)
        val represented = mutableSetOf<String>()
        val rows = state.order.mapNotNull { id ->
            val app = apps[id] ?: return@mapNotNull shortcuts[id]?.let(::shortcut)
            // Advanced mode can install additional instances of the same template.
            val identity = if (represented.add(app.catalogId)) app.catalogId else app.id
            val history = jobs[id].orEmpty()
            managed(identity, app, history.lastOrNull { it.active } ?: history.lastOrNull())
        }
        val (installed, pending) = rows.partition { it.installedId != null }
        val pendingById = pending.associateBy(StoreApp::catalogId)
        return installed + AppsCatalog.entries.filterNot { c -> installed.any { it.catalogId == c.id } }
            .map { pendingById[it.id] ?: available(it) } + pending.filter { AppsCatalog.find(it.catalogId) == null }
    }

    fun one(state: AppsState, catalogId: String): StoreApp? =
        list(state).firstOrNull { it.catalogId == catalogId || it.installedId == catalogId }

    fun installed(state: AppsState): List<StoreApp> = list(state).filter { it.installedId != null }

    fun updates(state: AppsState): List<StoreApp> = list(state).filter {
        it.installedId != null && it.availableVersion != null
    }

    /** Only successful update jobs are history; installed seeds are not recent updates. */
    fun recentlyUpdated(state: AppsState): List<StoreApp> = state.jobs.asReversed()
        .filter { it.isUpdateJob && it.stage == InstallStage.Completed }
        .distinctBy { it.appId }.mapNotNull { one(state, it.appId) }
        .filter { it.installedId != null }

    fun byCategory(state: AppsState, c: AppCategory): List<StoreApp> = list(state).filter { it.category == c }

    fun search(state: AppsState, query: String): List<StoreApp> {
        val term = query.trim()
        return list(state).filter { app ->
            listOf(app.name, app.summary, app.description, app.category.label).any { it.contains(term, ignoreCase = true) }
        }
    }

    private fun available(catalog: CatalogApp) = StoreApp(
        catalog.id, catalog.name, catalog.summary, catalog.description, catalog.category,
        catalog.iconKey, catalog.website, catalog.license, catalog.kind, StoreState.Available,
        0, null, null, null, false, null, false
    )

    private fun managed(identity: String, app: ManagedApp, job: AppJob?): StoreApp {
        val catalog = AppsCatalog.find(app.catalogId)
        val installed = job?.let { it.isUpdateJob || it.stage == InstallStage.Completed }
            ?: (app.status != AppStatus.Installing)
        val stage = when {
            job?.active == true -> when (job.stage) {
                InstallStage.Validating, InstallStage.PreparingStorage -> StoreStage.Preparing
                InstallStage.PullingImages, InstallStage.PreparingNativeService -> StoreStage.Downloading
                InstallStage.CreatingResources, InstallStage.Starting -> StoreStage.Installing
                InstallStage.HealthCheck -> StoreStage.FinishingSetup
                else -> null
            }
            installed && app.status != AppStatus.Failed && job?.stage != InstallStage.Failed -> StoreStage.Installed
            else -> null
        }
        val lifecycle = when {
            job?.active == true && job.isUpdateJob -> StoreState.Updating
            job?.active == true -> when (stage) {
                StoreStage.Downloading -> StoreState.Downloading
                StoreStage.Installing -> StoreState.Installing
                StoreStage.FinishingSetup -> StoreState.FinishingSetup
                else -> StoreState.Preparing
            }
            app.status == AppStatus.Failed || job?.stage == InstallStage.Failed -> StoreState.Failed
            job?.stage == InstallStage.Cancelled && !job.isUpdateJob -> StoreState.Available
            app.status == AppStatus.Installing -> StoreState.Preparing
            app.availableVersion != null -> StoreState.UpdateAvailable
            else -> StoreState.Installed
        }
        val progress = when {
            lifecycle == StoreState.Available -> 0
            job?.active == true || job?.stage == InstallStage.Failed ->
                if (job.isStoreJob) job.storeProgress else job.progressPercent
            installed -> 100
            else -> app.progress
        }
        return StoreApp(
            identity, app.name, catalog?.summary ?: when (app.localMetadata?.type) {
                io.nexora.mock.apps.data.LocalAppType.AndroidApk -> "Local Android app"
                io.nexora.mock.apps.data.LocalAppType.ArchPackage -> "Local Arch package"
                else -> "Local app"
            },
            catalog?.description ?: when (app.localMetadata?.type) {
                io.nexora.mock.apps.data.LocalAppType.ArchPackage -> "An Arch package reference saved in Demo Mode. Nothing is extracted, installed, or run."
                else -> "A local app reference saved in Demo Mode. No package is installed."
            },
            catalog?.category ?: AppCategory.Utilities, app.iconKey ?: catalog?.iconKey.orEmpty(),
            catalog?.website.orEmpty(), catalog?.license.orEmpty(), app.kind,
            lifecycle, progress.coerceIn(0, 100), stage, app.version.takeIf { installed }, app.availableVersion,
            app.pinned, app.id.takeIf { installed }, installed || lifecycle == StoreState.Failed,
            canRestart = installed && app.status == AppStatus.Running && job?.active != true &&
                (app.kind == AppKind.ServerApp || app.kind == AppKind.Podman)
        )
    }

    private fun shortcut(shortcut: AppShortcut) = StoreApp(
        shortcut.id, shortcut.name, "Saved website", "A shortcut to a saved website.", AppCategory.Utilities,
        shortcut.iconKey.orEmpty(), shortcut.url, "", AppKind.WebShortcut, StoreState.Installed,
        100, StoreStage.Installed, null, null, shortcut.pinned, shortcut.id, true
    )
}
