package io.nexora.mock.store

import io.nexora.mock.apps.data.*
import io.nexora.mock.apps.store.StoreProjection
import org.junit.Assert.*
import org.junit.Test

class StoreIntegrationTest {
    private fun repository() = PersistentAppsRepository("integration", MemoryAppsStore())

    @Test fun recentUpdatesExcludeSeededAndCanceledJobs() {
        val repo = repository()
        assertTrue(StoreProjection.recentlyUpdated(repo.state.value).isEmpty())
        assertTrue(repo.update("immich").success)
        assertTrue(repo.cancel("immich").success)
        assertTrue(StoreProjection.recentlyUpdated(repo.state.value).isEmpty())
        assertEquals(StoreState.UpdateAvailable, StoreProjection.one(repo.state.value, "immich")!!.state)
        assertTrue(repo.update("immich").success)
        assertTrue(repo.advance(30).success)
        assertEquals(listOf("immich"), StoreProjection.recentlyUpdated(repo.state.value).map { it.catalogId })
    }

    @Test fun homePinsAreOptInAndFollowRemoval() {
        val repo = repository()
        assertTrue(StoreProjection.installed(repo.state.value).none { it.onHome })
        assertTrue(repo.saveWebApp("LAN", "http://192.168.1.2:8080", "homepage", true).success)
        val pinned = StoreProjection.installed(repo.state.value).single { it.onHome }
        assertEquals(AppKind.WebShortcut, pinned.kind)
        assertTrue(repo.toggleHome(pinned.catalogId).success)
        assertFalse(StoreProjection.one(repo.state.value, pinned.catalogId)!!.onHome)
        assertTrue(repo.remove(pinned.catalogId).success)
        assertNull(StoreProjection.one(repo.state.value, pinned.catalogId))
    }
}
