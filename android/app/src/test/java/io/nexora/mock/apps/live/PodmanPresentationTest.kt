package io.nexora.mock.apps.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PodmanPresentationTest {
    private val id = "1".repeat(64)

    @Test
    fun onlyFreshAuthorizedUpdatesInTheSelectedRuntimeCanBeApplied() {
        val now = Instant.parse("2026-12-21T12:00:00Z")
        val item = JSONObject().put("state", "available").put("can_apply", true).put("id", id)
            .put("context", "photos").put("checked_at", "2026-12-21T11:00:00Z")
        assertTrue(freshApplyTarget(item, "photos", now))
        assertFalse(freshApplyTarget(item, "other", now))
        assertFalse(freshApplyTarget(item, "photos", now.plusSeconds(6 * 60 * 60)))
        assertFalse(freshApplyTarget(item.put("stale", true), "photos", now))
        assertFalse(freshApplyTarget(item.put("stale", false).put("can_apply", false), "photos", now))
    }

    @Test
    fun applyOnlySendsAVersionWhenReviewIncludesTheExactRelease() {
        assertEquals("podman/updates/apply?context=photos&id=$id", PodmanRequest.apply("photos", id).path)
        assertEquals("podman/updates/apply?context=photos&id=$id&version=v4.1.0",
            PodmanRequest.apply("photos", id, "v4.1.0").path)
        assertTrue(runCatching { PodmanRequest.apply("photos", id, "v4.1.0&version=v4.2.0") }.isFailure)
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
