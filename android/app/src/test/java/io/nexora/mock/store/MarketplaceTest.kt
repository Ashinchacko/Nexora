package io.nexora.mock.store

import io.nexora.mock.R
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.AppKind
import io.nexora.mock.apps.data.AppsCatalog
import io.nexora.mock.apps.data.AppsCodec
import io.nexora.mock.apps.data.AppsSeed
import io.nexora.mock.apps.data.MemoryAppsStore
import io.nexora.mock.apps.data.PersistentAppsRepository
import io.nexora.mock.apps.data.StoreStage
import io.nexora.mock.apps.data.StoreState
import io.nexora.mock.apps.store.StoreProjection
import io.nexora.mock.apps.store.knownIconKeys
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MarketplaceTest {
    private fun repository() = PersistentAppsRepository("marketplace-test", MemoryAppsStore())

    @Test fun catalogIdsAndVectorDrawablesCoverFrozenCatalog() {
        val entries = AppsCatalog.entries
        assertEquals(29, entries.size)
        assertEquals(29, entries.map { it.id }.toSet().size)
        val keys = entries.map { it.iconKey }.toSet()
        assertEquals(29, keys.size)
        assertEquals(keys, knownIconKeys())
        keys.forEach { key ->
            val resource = R.drawable::class.java.getField("ic_app_$key").getInt(null)
            assertNotEquals("drawable for $key", 0, resource)
        }
    }

    @Test fun projectionShowsSeededAppsUpdatesAndAvailableCatalogInOrder() {
        val seed = AppsSeed.state()
        val installed = StoreProjection.installed(seed)
        assertEquals(seed.order, installed.map { it.installedId })
        assertEquals(installed, StoreProjection.list(seed).take(installed.size))
        assertEquals(listOf("immich", "syncthing"), StoreProjection.updates(seed).map { it.catalogId })
        assertEquals(StoreState.UpdateAvailable, StoreProjection.one(seed, "immich")!!.state)
        assertEquals(StoreState.Installed, StoreProjection.one(seed, "jellyfin")!!.state)
        assertEquals(StoreState.Available, StoreProjection.one(seed, "navidrome")!!.state)
        assertTrue(StoreProjection.byCategory(seed, AppCategory.PhotosMedia).all { it.category == AppCategory.PhotosMedia })
        assertEquals("navidrome", StoreProjection.search(seed, "  NaViDRoMe ").single().catalogId)
    }

    @Test fun duplicateOneTapInstallDoesNotEnqueueASecondJob() {
        val repo = repository()
        assertTrue(repo.install("navidrome").success)
        val queued = repo.state.value
        val duplicate = repo.install("navidrome")
        assertFalse(duplicate.success)
        assertEquals("Already installing", duplicate.message)
        assertEquals(queued, repo.state.value)
        assertEquals(1, repo.state.value.jobs.count { it.active })
    }

    @Test fun installationProgressSurvivesReloadAndCompletesAtTwentySeconds() {
        val store = MemoryAppsStore()
        val repo = PersistentAppsRepository("marketplace-test", store)
        val id = repo.install("navidrome").id
        assertNotNull(id)
        val restored = PersistentAppsRepository("marketplace-test", store)
        fun expect(state: StoreState, stage: StoreStage, progress: Int) {
            val app = StoreProjection.one(restored.state.value, "navidrome")!!
            assertEquals(state, app.state)
            assertEquals(stage, app.stage)
            assertEquals(progress, app.progress)
            assertEquals(if (state == StoreState.Installed) id else null, app.installedId)
        }
        expect(StoreState.Preparing, StoreStage.Preparing, 0)
        assertTrue(restored.advance(3).success)
        expect(StoreState.Downloading, StoreStage.Downloading, 15)
        assertTrue(restored.advance(8).success)
        expect(StoreState.Installing, StoreStage.Installing, 55)
        assertTrue(restored.advance(7).success)
        expect(StoreState.FinishingSetup, StoreStage.FinishingSetup, 90)
        assertTrue(restored.advance(1).success)
        expect(StoreState.FinishingSetup, StoreStage.FinishingSetup, 95)
        assertTrue(restored.advance(1).success)
        expect(StoreState.Installed, StoreStage.Installed, 100)
    }

    @Test fun removingInstalledCatalogAppReturnsItToAvailable() {
        val repo = repository()
        val installedId = repo.install("navidrome").id!!
        assertTrue(repo.advance(20).success)
        assertTrue(repo.remove("navidrome").success)
        val state = repo.state.value
        assertEquals(StoreState.Available, StoreProjection.one(state, "navidrome")!!.state)
        assertFalse(StoreProjection.installed(state).any { it.catalogId == "navidrome" })
        assertNull(state.app(installedId))
        assertTrue(state.jobs.none { it.appId == installedId })
        assertTrue(state.resources.none { it.appId == installedId })
    }

    @Test fun v1PayloadDecodesWithMarketplaceDefaultsAndReencodesAsV2() {
        val legacy = """
            {"v":1,"now":0,"next":3,"rev":4,"order":["app-1","link-2"],
             "shortcuts":[{"id":"link-2","name":"Router","url":"https://router.example.test","pin":true}],
             "apps":[{"id":"app-1","catalog":"syncthing","name":"Syncthing","mode":"Native",
                      "version":"demo-syncthing-v1","port":8384,"volume":"array-data","path":"/mnt/data/apps/syncthing",
                      "status":"Running","pin":true,"cpu":1.0,"memory":1024,"env":{}}],
             "resources":[],"jobs":[],"logs":[]}
        """.trimIndent()
        val restored = AppsCodec.decode(legacy)
        val app = restored.apps.single()
        assertEquals(listOf("app-1", "link-2"), restored.order)
        assertEquals(AppKind.ServerApp, app.kind)
        assertNull(app.availableVersion)
        assertNull(app.iconKey)
        assertEquals(0, app.progress)
        assertNull(restored.shortcuts.single().iconKey)
        assertEquals(StoreState.Installed, StoreProjection.one(restored, "syncthing")!!.state)
        val upgraded = AppsCodec.encode(restored)
        assertEquals(2, JSONObject(upgraded).getInt("v"))
        assertEquals(restored, AppsCodec.decode(upgraded))
    }
}
