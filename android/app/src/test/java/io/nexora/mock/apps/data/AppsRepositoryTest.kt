package io.nexora.mock.apps.data

import io.nexora.mock.files.data.FileVolume
import org.junit.Assert.*
import org.junit.Test

class AppsRepositoryTest {
    private fun request(mode: AppMode = AppMode.Podman, port: Int = 9283, path: String = "/mnt/data/new/immich") = InstallRequest("immich", mode, "array-data", path, port, "demo-immich-v1")
    @Test fun catalogHasBrandingAndOnlyExplicitTemplates() {
        assertEquals(29, AppsCatalog.entries.size)
        assertTrue(AppsCatalog.entries.all { validWebUrl(it.officialUrl) })
        assertEquals(setOf("immich", "syncthing"), AppsCatalog.entries.filter { it.installable }.map { it.id }.toSet())
        assertEquals(4, AppsCatalog.find("immich")!!.services.size)
        assertTrue(AppsCatalog.find("immich")!!.releaseNote.contains("v1.132.3"))
        assertEquals(setOf(AppMode.Native, AppMode.Podman), AppsCatalog.find("syncthing")!!.modes)
    }
    @Test fun persistentProfileShortcutsPinsAndOrderAreAtomic() {
        val store = MemoryAppsStore(); val a = PersistentAppsRepository("a", store)
        val link = a.saveShortcut("Router", "https://router.example.test:8443").id!!
        assertTrue(a.togglePin(link).success); assertTrue(a.reorder(a.state.value.order.reversed()).success)
        assertEquals(a.state.value, PersistentAppsRepository("a", store).state.value)
        assertNotEquals(a.state.value, PersistentAppsRepository("b", store).state.value)
        val before = a.state.value
        assertFalse(a.saveShortcut("No", "javascript:alert(1)").success)
        assertFalse(a.saveShortcut("No", "https://name:secret@example.test").success)
        assertFalse(a.reorder(listOf(link)).success); assertFalse(a.removeShortcut(link, "yes").success)
        assertEquals(before, a.state.value)
        assertTrue(a.removeShortcut(link, "REMOVE Router").success)
    }
    @Test fun installationIsReleaseAwarePortAndMountChecked() {
        val a = PersistentAppsRepository("a", MemoryAppsStore())
        for (bad in listOf(request(port = 2283), request(port = 22), request(port = 65536), request(path = "/mnt/other/new"), request(path = "/mnt/data/apps/immich/child"), request(path = "/mnt/data"), request(path = "/../../escape"), request().copy(version = "latest"), request(AppMode.Native))) assertFalse(a.install(bad).success)
        assertFalse(a.install(request().copy(catalogId = "jellyfin")).success)
        assertTrue(a.install(request()).success)
        assertFalse(a.install(request(path = "/mnt/data/other")).success)
    }
    @Test fun progressSurvivesRepositoryRecreationAndScreenAbsence() {
        val store = MemoryAppsStore(); val a = PersistentAppsRepository("a", store)
        val id = a.install(request()).id!!; assertTrue(a.advance(12).success)
        assertEquals(InstallStage.PullingImages, a.state.value.jobs.last().stage)
        val b = PersistentAppsRepository("a", store); assertEquals(40, b.state.value.jobs.last().progressPercent)
        assertTrue(b.advance(18).success); assertEquals(AppStatus.Running, b.state.value.app(id)!!.status)
        assertEquals(4, b.state.value.resources(id).count { it.kind == ResourceKind.Container })
        assertTrue(b.state.value.resources(id).any { it.kind == ResourceKind.Pod })
        assertTrue(b.state.value.app(id)!!.environment.values.all { it == "••••••••" })
        assertTrue(b.state.value.logs.any { it.appId == id && it.message.contains("Completed") })
    }
    @Test fun unavailableStorageFailsJobsAndSupportsRetry() {
        var available = true; val volumes = { listOf(FileVolume("array-data", "Data", "/mnt/data", available, "")) }
        val a = PersistentAppsRepository("a", MemoryAppsStore(), volumes)
        val id = a.install(request()).id!!; available = false; a.advance(10)
        val job = a.state.value.jobs.last(); assertEquals(InstallStage.Failed, job.stage)
        assertEquals(AppStatus.Failed, a.state.value.app(id)!!.status); assertFalse(a.retryJob(job.id).success)
        available = true; assertTrue(a.retryJob(job.id).success); a.advance(30); assertEquals(AppStatus.Running, a.state.value.app(id)!!.status)
    }
    @Test fun cancelRetryNativeAndDestructiveConfirmation() {
        val a = PersistentAppsRepository("a", MemoryAppsStore())
        val id = a.install(InstallRequest("syncthing", AppMode.Native, "array-data", "/mnt/data/sync-new", 9384, "demo-syncthing-v1")).id!!
        val j = a.state.value.jobs.last().id
        assertTrue(a.cancelJob(j).success); assertFalse(a.appAction(id, ResourceAction.Start).success)
        assertTrue(a.retryJob(j).success); a.advance(12)
        assertEquals(InstallStage.PreparingNativeService, a.state.value.jobs.last().stage)
        a.advance(18)
        assertTrue(a.state.value.resources(id).isEmpty()); assertFalse(a.appAction(id, ResourceAction.Pause).success)
        assertTrue(a.appAction(id, ResourceAction.Stop).success); assertTrue(a.appAction(id, ResourceAction.Start).success)
        assertFalse(a.appAction(id, ResourceAction.Remove, "yes").success)
        assertTrue(a.appAction(id, ResourceAction.Remove, "REMOVE Syncthing").success)
        assertNull(a.state.value.app(id)); assertTrue(a.state.value.jobs.none { it.appId == id })
    }
    @Test fun podmanDependenciesAndApplicableLifecycleAreEnforced() {
        val a = PersistentAppsRepository("a", MemoryAppsStore()); val id = "app-seed-immich"
        val rs = a.state.value.resources(id)
        val db = rs.first { it.name == "database" }; val server = rs.first { it.name == "immich-server" }
        val volume = rs.first { it.kind == ResourceKind.Volume }
        assertFalse(a.resourceAction(volume.id, ResourceAction.Start).success)
        assertFalse(a.resourceAction(db.id, ResourceAction.Stop).success)
        assertFalse(a.resourceAction(volume.id, ResourceAction.Remove, "REMOVE ${volume.name}").success)
        assertTrue(a.resourceAction(server.id, ResourceAction.Stop).success)
        assertTrue(a.resourceAction(db.id, ResourceAction.Stop).success)
        assertFalse(a.resourceAction(server.id, ResourceAction.Start).success)
        assertTrue(a.resourceAction(db.id, ResourceAction.Start).success)
        assertTrue(a.resourceAction(server.id, ResourceAction.Start).success)
        assertTrue(a.appAction(id, ResourceAction.Pause).success)
        assertTrue(a.appAction(id, ResourceAction.Resume).success)
    }
    @Test fun staleOwnersRefreshAndCorruptStorageFailsClosed() {
        val store = MemoryAppsStore(); val a = PersistentAppsRepository("a", store); val b = PersistentAppsRepository("a", store)
        a.saveShortcut("A", "https://a.test"); b.saveShortcut("B", "https://b.test")
        assertEquals(2, b.state.value.shortcuts.size)
        store.save("a", "not json"); val bad = PersistentAppsRepository("a", store)
        assertNotNull(bad.state.value.persistenceWarning); assertFalse(bad.saveShortcut("C", "https://c.test").success)
    }
    @Test fun projectionsRetainStableIdentitiesAndNeverProduceExecutableUnits() {
        val s = AppsSeed.state()
        assertEquals(5, AppsAdapters.health(s).size)
        assertEquals(5, AppsAdapters.services(s).size)
        assertTrue(AppsAdapters.services(s).all { it.unit.startsWith("#") })
        assertTrue(AppsAdapters.containers(s).none { it.name == "syncthing" })
        assertEquals(setOf("array-data"), AppsAdapters.storageDependencies(s).flatMap { it.dependsOn }.toSet())
        assertEquals(s, AppsCodec.decode(AppsCodec.encode(s)))
        val raw = AppsCodec.encode(s.copy(apps = s.apps.map { if (it.catalogId == "immich") it.copy(environment = mapOf("DB_PASSWORD" to "cleartext-secret")) else it }))
        assertTrue(runCatching { AppsCodec.decode(raw) }.isFailure)
    }
    @Test fun missingTemplateResourcesCannotBeStartedAsHealthy() {
        val store = MemoryAppsStore()
        val a = PersistentAppsRepository("a", store)
        val id = "app-seed-immich"
        val resources = a.state.value.resources(id)
        val app = a.state.value.app(id)!!
        val server = resources.first { it.name == "immich-server" }
        assertFalse(a.resourceAction(server.id, ResourceAction.Remove, "REMOVE immich-server").success)
        assertTrue(a.resourceAction(server.id, ResourceAction.Stop).success)
        assertFalse(a.resourceAction(server.id, ResourceAction.Remove).success)
        assertTrue(a.resourceAction(server.id, ResourceAction.Remove, "REMOVE immich-server").success)
        val reloaded = PersistentAppsRepository("a", store).state.value
        assertEquals(resources - server, reloaded.resources(id))
        assertEquals(app.volumeId, reloaded.app(id)?.volumeId)
        assertEquals(app.storagePath, reloaded.app(id)?.storagePath)
        assertFalse(a.appAction(id, ResourceAction.Restart).success)
    }
    @Test fun storeFailureDoesNotPublishPartialMutation() {
        val store = object : AppsStore { override fun load(profileId: String): String? = null; override fun save(profileId: String, value: String) { error("disk full") } }
        val a = PersistentAppsRepository("a", store); val before = a.state.value
        assertFalse(a.install(request()).success); assertEquals(before, a.state.value)
    }
}
