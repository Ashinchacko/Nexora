package io.nexora.mock

import io.nexora.mock.apps.data.*
import io.nexora.mock.demo.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** A read-through view: application state is authoritative for its services and containers. */
internal fun projectApps(demo: DemoState, apps: AppsState): DemoState {
    val nativeSyncthing = apps.apps.firstOrNull { it.catalogId == "syncthing" && it.mode == AppMode.Native }
    val appServices = AppsAdapters.services(apps).map { service ->
        if (nativeSyncthing != null && service.id == "nexora-${nativeSyncthing.id}.service") service.copy(id = "syncthing.service") else service
    }
    val overridden = appServices.map { it.id }.toSet()
    return demo.copy(services = demo.services.filterNot { it.id in overridden || it.id == "syncthing.service" } + appServices,
        containers = AppsAdapters.containers(apps))
}

internal class AppsDemoProjection(private val base: DemoRepository, private val apps: AppsRepository, scope: CoroutineScope) : DemoRepository by base {
    override val state = combine(base.state, apps.state, ::projectApps).stateIn(scope, SharingStarted.Eagerly, projectApps(base.state.value, apps.state.value))
    private fun appForService(id: String): ManagedApp? = apps.state.value.apps.firstOrNull {
        id == "nexora-${it.id}.service" || (id == "syncthing.service" && it.catalogId == "syncthing" && it.mode == AppMode.Native)
    }
    override fun serviceAction(id: String, action: ServiceAction): OperationResult {
        val app = appForService(id) ?: return base.serviceAction(id, action)
        val mapped = when(action) { ServiceAction.Start -> ResourceAction.Start; ServiceAction.Stop -> ResourceAction.Stop; ServiceAction.Restart -> ResourceAction.Restart; else -> return OperationResult(false, "Unsupported for simulated app services") }
        return apps.appAction(app.id, mapped).let { OperationResult(it.success, it.message) }
    }
    override fun saveUnit(id: String, text: String): OperationResult = if (appForService(id) != null) OperationResult(false, "Simulated app service is read-only") else base.saveUnit(id, text)
    override fun containerAction(id: String, action: ContainerAction): OperationResult {
        if (apps.state.value.resources.none { it.id == id }) return base.containerAction(id, action)
        val result = apps.resourceAction(id, when(action) { ContainerAction.Start -> ResourceAction.Start; ContainerAction.Stop -> ResourceAction.Stop; ContainerAction.Restart -> ResourceAction.Restart; ContainerAction.Pause -> ResourceAction.Pause; ContainerAction.Resume -> ResourceAction.Resume })
        return OperationResult(result.success, result.message)
    }
}
