package io.nexora.mock.apps.data

import io.nexora.mock.apps.launcher.validateLocalAppMetadata
import io.nexora.mock.files.data.FileVolume
import org.junit.Assert.*
import org.junit.Test

class LocalAppsStateTest {
    @Test fun typedImportsAreMetadataOnlyPersistentAndDuplicateSafe() {
        val store = MemoryAppsStore()
        val repo = PersistentAppsRepository("local", store)
        assertFalse(repo.addLocalApp("Unvalidated", null).success)
        for ((file, type) in listOf("Photos.apk" to LocalAppType.AndroidApk, "sync.pkg.tar.zst" to LocalAppType.ArchPackage)) {
            val metadata = validateLocalAppMetadata(file, 2048)!!
            assertEquals(type, metadata.type)
            val id = repo.importLocalApp(metadata, file, "immich").id!!
            assertFalse(repo.importLocalApp(metadata, "Duplicate", null).success)
            assertTrue(repo.state.value.resources(id).isEmpty())
            assertEquals(AppMode.Native, repo.state.value.app(id)!!.mode)
            assertEquals(metadata, PersistentAppsRepository("local", store).state.value.app(id)!!.localMetadata)
        }
        assertTrue(repo.state.value.jobs.isEmpty())
    }

    @Test fun unsupportedArchivesPathsMimeAndForgedMetadataFailClosed() {
        for (name in listOf("source.zip", "bundle.tar.gz", "script.sh", "../evil.apk", "x.apk/evil", "C:\\x.apk")) {
            assertNull(name, validateLocalAppMetadata(name, 100))
        }
        assertNull(validateLocalAppMetadata("x.apk", 0))
        assertNull(validateLocalAppMetadata("x.apk", 100, "text/plain"))
        assertNull(validateLocalAppMetadata("x.json", 2, manifestBytes = "{}".toByteArray()))
        val repo = PersistentAppsRepository("local", MemoryAppsStore())
        assertFalse(repo.importLocalApp(LocalAppMetadata("fake.zip", 10, LocalAppType.AndroidApk), "Fake", null).success)
    }

    @Test fun onlyKnownManifestCanQueueDeploymentAndDuplicatesAreRejected() {
        val text = """{"format":"nexora-app-simulation-v1","catalogId":"syncthing","version":"demo-syncthing-v1","mode":"Native","volumeId":"array-data","storagePath":"/mnt/data/import-sync","port":9384,"name":"Sync"}"""
        val bytes = text.toByteArray()
        val metadata = validateLocalAppMetadata("sync.json", bytes.size.toLong(), manifestBytes = bytes)!!
        val repo = PersistentAppsRepository("manifest", MemoryAppsStore())
        assertFalse(repo.importLocalApp(metadata, "Sync", null).success)
        assertTrue(repo.remove("syncthing").success)
        assertTrue(repo.importLocalApp(metadata, "Sync", null).success)
        assertFalse(repo.importLocalApp(metadata, "Sync", null).success)
        assertEquals(1, repo.state.value.jobs.count { it.active })
        val unknown = text.replace("demo-syncthing-v1", "latest").toByteArray()
        assertNull(validateLocalAppMetadata("sync.json", unknown.size.toLong(), manifestBytes = unknown))
    }

    @Test fun explicitPinsAndLocalIconsPersistButNewProfilesAreUnpinned() {
        val store = MemoryAppsStore()
        val repo = PersistentAppsRepository("pins", store)
        assertTrue(repo.state.value.apps.none { it.pinned })
        assertTrue(repo.toggleHome("immich").success)
        val icon = "local-icon:" + "a".repeat(64) + "/12345678-1234-1234-1234-123456789abc.png"
        assertTrue(validLocalIconKey(icon))
        assertFalse(validLocalIconKey(icon.replace("12345678", "../12345")))
        val id = repo.saveWebApp("Router", "https://router.test", icon, true).id!!
        val restored = PersistentAppsRepository("pins", store)
        assertTrue(restored.state.value.apps.first { it.catalogId == "immich" }.pinned)
        assertEquals(icon, restored.state.value.shortcuts.single().iconKey)
        assertTrue(restored.remove(id).success)
        assertTrue(PersistentAppsRepository("pins", store).state.value.shortcuts.isEmpty())
    }

    @Test fun updatesAreAtomicPersistentRetryableAndKeepVersionUntilCompletion() {
        var available = true
        val store = MemoryAppsStore()
        val volumes = { listOf(FileVolume("array-data", "Data", "/mnt/data", available, "")) }
        val repo = PersistentAppsRepository("updates", store, volumes)
        val original = repo.state.value.apps.first { it.catalogId == "immich" }
        assertTrue(repo.update("immich").success)
        assertFalse(repo.update("immich").success)
        assertTrue(repo.advance(3).success)
        assertEquals(InstallStage.PullingImages, repo.state.value.jobs.last().stage)
        available = false
        repo.advance(1)
        val failed = repo.state.value.jobs.last()
        assertEquals(InstallStage.Failed, failed.stage)
        assertEquals(original.version, repo.state.value.app(original.id)!!.version)
        assertFalse(repo.retryJob(failed.id).success)
        available = true
        val restored = PersistentAppsRepository("updates", store, volumes)
        assertTrue(restored.retryJob(failed.id).success)
        restored.advance(20)
        assertEquals(original.availableVersion, restored.state.value.app(original.id)!!.version)
        assertNull(restored.state.value.app(original.id)!!.availableVersion)
        assertTrue(restored.state.value.jobs.last().isUpdateJob)
        assertEquals(InstallStage.Completed, restored.state.value.jobs.last().stage)
        assertEquals(repo.state.value.resources(original.id).map { it.id }, restored.state.value.resources(original.id).map { it.id })
        assertTrue(restored.update("syncthing").success)
        assertTrue(restored.cancel("syncthing").success)
        assertNotNull(restored.state.value.apps.first { it.catalogId == "syncthing" }.availableVersion)
        assertTrue(restored.update("syncthing").success)
    }
}
