package io.nexora.mock.apps.data

import io.nexora.mock.demo.DemoContainer
import io.nexora.mock.demo.DemoService
import io.nexora.mock.demo.ServiceStatus
import io.nexora.mock.files.data.FileVolume
import io.nexora.mock.raid.data.RaidDependency
import io.nexora.mock.raid.data.RaidNodeKind
import io.nexora.mock.raid.data.RaidState
import java.time.Instant

data class AppHealth(val id: String, val name: String, val status: AppStatus, val detail: String)
object AppsAdapters {
    fun health(s: AppsState) = s.apps.map { AppHealth(it.id, it.name, it.status, "${it.mode} · ${it.version} · simulated") }
    fun containers(s: AppsState) = s.resources.filter { it.kind == ResourceKind.Container }.map { r ->
        val a = s.app(r.appId)!!
        DemoContainer(r.id, r.name, r.image ?: "demo", r.status.name, "${a.port} (demo app endpoint)", if(r.status == AppStatus.Running) a.memoryBytes else 0L, if(r.status == AppStatus.Running) a.cpuPercent else 0.0)
    }
    fun services(s: AppsState) = s.apps.map { a -> DemoService("nexora-${a.id}.service", "${a.name} (${a.mode}, simulated)", when(a.status) { AppStatus.Running -> ServiceStatus.Running; AppStatus.Failed -> ServiceStatus.Failed; else -> ServiceStatus.Stopped }, true, memoryBytes = a.memoryBytes, cpuPercent = a.cpuPercent, since = Instant.ofEpochMilli(s.now), unit = "# Read-only simulated application; no executable unit content", dependencies = listOf("network.target", "${a.volumeId}.mount")) }
    fun volumes(s: RaidState): List<FileVolume> = s.arrays.map { FileVolume(it.id, it.name, it.volumePath, s.mountedAvailable(it), "Storage-managed virtual volume") }
    /** Merge these into a storage preview's dependency projection, never persist over RAID's authority. */
    fun storageDependencies(s: AppsState) = s.apps.map { RaidDependency("apps-${it.id}", it.name, RaidNodeKind.Service, setOf(it.volumeId), active = true) }
}
