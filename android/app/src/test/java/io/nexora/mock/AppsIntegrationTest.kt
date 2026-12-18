package io.nexora.mock

import io.nexora.mock.apps.data.*
import io.nexora.mock.demo.*
import io.nexora.mock.files.data.MemoryFilesStore
import io.nexora.mock.raid.data.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.*
import org.junit.Test

class AppsIntegrationTest {
    @Test fun profilePersistenceAndLiveVolumeEligibility() {
        val raid = MemoryRaidStore(); val files = MemoryFilesStore(); val apps = MemoryAppsStore()
        val one = ProfileStorage("one", raid, files, true, apps)
        assertTrue(one.apps.saveShortcut("Panel", "http://192.168.1.5:3000").success)
        assertEquals(1, ProfileStorage("one", raid, files, true, apps).apps.state.value.shortcuts.size)
        assertTrue(ProfileStorage("two", raid, files, true, apps).apps.state.value.shortcuts.isEmpty())
        val op = RaidOperation.ArrayAction(RaidSeed.DATA, RaidArrayAction.Unmount)
        val p = one.raid.preview(op)
        assertTrue(one.raid.dispatch(RaidRequest(op, p.confirmation, p.identityToken)).success)
        assertTrue(one.apps.advance(5).success)
        assertTrue(one.apps.state.value.apps.all { it.status == AppStatus.Failed })
        assertTrue(one.files.state.value.volumes.isEmpty())
    }
    @Test fun nativeServiceAndContainerActionsShareAppsAuthority() {
        val storage = ProfileStorage("one", MemoryRaidStore(), MemoryFilesStore(), true, MemoryAppsStore())
        val projection = AppsDemoProjection(InMemoryDemoRepository(), storage.apps, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        assertEquals(1, projection.state.value.services.count { it.id == "syncthing.service" })
        assertTrue(projection.serviceAction("syncthing.service", ServiceAction.Stop).success)
        assertEquals(AppStatus.Stopped, storage.apps.state.value.apps.first { it.catalogId == "syncthing" }.status)
        assertEquals(ServiceStatus.Stopped, projection.state.value.services.first { it.id == "syncthing.service" }.status)
        assertFalse(projection.saveUnit("syncthing.service", "unsafe").success)
        val container = storage.apps.state.value.resources.first { it.kind == ResourceKind.Container }
        assertEquals(storage.apps.state.value.resources.count { it.kind == ResourceKind.Container }, projection.state.value.containers.count { it.id.startsWith("app-") })
        assertTrue(projection.state.value.containers.any { it.id == container.id })
    }
}
