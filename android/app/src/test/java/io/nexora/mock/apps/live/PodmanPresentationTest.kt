package io.nexora.mock.apps.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodmanPresentationTest {
    private val id = "1".repeat(64)

    @Test
    fun availableManualUpdateSuppressesUpToDateMessage() {
        val current = JSONObject().put("state", "up_to_date")
        val manual = JSONObject().put("state", "available").put("can_apply", false)
        val automatic = JSONObject().put("state", "available").put("can_apply", true)
        assertTrue(manualUpdate(manual))
        assertFalse(manualUpdate(automatic))
        assertTrue(allAutomaticUpdatesCurrent(listOf(current), emptyList()))
        assertFalse(allAutomaticUpdatesCurrent(listOf(current), listOf(manual)))
    }

    @Test
    fun containerSearchMatchesNamesAndImagesWithinTheSelectedStatusFilter() {
        val running = PodmanRow("photos", id, "Front Door", "running", "registry.example.test/photos:stable")
        val stopped = PodmanRow("system", "2".repeat(64), "Photos worker", "exited")
        val paused = PodmanRow("photos", "3".repeat(64), "PhotoS audit", "paused")
        val inventory = listOf(running, stopped, paused)

        assertEquals(inventory, filteredContainers(inventory, " PHOTOS ", LiveContainerFilter.All))
        assertEquals(listOf(running), filteredContainers(inventory, "photos", LiveContainerFilter.Running))
        assertEquals(listOf(stopped), filteredContainers(inventory, "photos", LiveContainerFilter.Stopped))
        assertEquals(emptyList<PodmanRow>(), filteredContainers(inventory, "unrelated", LiveContainerFilter.All))
    }

    @Test
    fun responseRowsCannotCrossRuntimeContextOrIntroduceUnrecognizedActions() {
        val response = JSONObject("""{
            "context":"photos",
            "id":"$id",
            "name":"Server",
            "state":"running",
            "actions":["restart","delete","exec"]
        }""")

        assertNull(PodmanRow.decode(response, "system", PodmanKind.Containers))
        val parsed = PodmanRow.decode(response, "photos", PodmanKind.Containers)
        assertEquals("photos", parsed?.context)
        assertEquals(listOf("restart"), parsed?.actions)

        response.put("id", "deadbeef")
        assertNull(PodmanRow.decode(response, "photos", PodmanKind.Containers))
    }
}
