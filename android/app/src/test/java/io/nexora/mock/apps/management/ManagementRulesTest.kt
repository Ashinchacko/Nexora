package io.nexora.mock.apps.management

import io.nexora.mock.apps.data.*
import org.junit.Assert.*
import org.junit.Test

class ManagementRulesTest {
    private val state = AppsSeed.state()
    private val server = state.resources.first { it.name == "immich-server" }
    @Test fun searchIntersectsCategoryAndTrimsInput() {
        assertEquals(listOf("immich"), matchingApps("  IMMICH ", "Photos & Media").map { it.id })
        assertTrue(matchingApps("Immich", "Media").isEmpty())
        assertEquals(setOf("immich", "syncthing"), matchingApps("", "All").filter { it.installable }.map { it.id }.toSet())
    }
    @Test fun menusRespectReferencesAndRuntimeState() {
        val image = state.resources.first { it.id in server.dependencies && it.kind == ResourceKind.Image }
        assertTrue(applicableActions(state, image).isEmpty())
        val database = state.resources.first { it.name == "database" }
        assertFalse(ResourceAction.Stop in applicableActions(state, database)); assertFalse(ResourceAction.Pause in applicableActions(state, database))
        assertEquals(setOf(ResourceAction.Stop, ResourceAction.Pause, ResourceAction.Restart), applicableActions(state, server).toSet())
        assertTrue(ResourceAction.Remove in applicableActions(state, server.copy(status = AppStatus.Stopped)))
    }
    @Test fun containerSearchIntersectsStatusAndKeepsOtherStatesInAll() {
        val containers = listOf(
            server,
            server.copy(id = "stopped", name = "stopped-server", status = AppStatus.Stopped),
            server.copy(id = "failed", name = "failed-server", status = AppStatus.Failed),
            server.copy(id = "other", name = "other", status = AppStatus.Stopped)
        )
        assertEquals(containers, searchContainers(containers, "", ContainerFilter.All))
        assertEquals(listOf(server), searchContainers(containers, "  SERVER ", ContainerFilter.Running))
        assertEquals(listOf(containers[1]), searchContainers(containers, "server", ContainerFilter.Stopped))
        assertEquals(2, containers.count { ContainerFilter.Stopped.includes(it.status) })
        assertTrue(searchContainers(containers, "unknown", ContainerFilter.All).isEmpty())
    }
}
