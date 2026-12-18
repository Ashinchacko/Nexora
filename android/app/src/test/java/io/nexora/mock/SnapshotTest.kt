package io.nexora.mock

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant

class SnapshotTest {
    private val fixture = File("src/main/assets/nexora-snapshot-v1.json").readText()

    @Test fun readsRealZeroAndPartialStorageIndependently() {
        val sample = parseSnapshot(fixture)
        assertEquals("arch-home", sample.hostName)
        assertEquals(0.0, sample.cpuUsagePercent!!, 0.0)
        assertEquals(1, sample.missingCount)
        assertEquals(55L * 1024 * 1024 * 1024, sample.filesystems[0].availableBytes)
        assertNull(sample.filesystems[1].availableBytes)
        assertEquals(0.25f, sample.filesystems[1].usedFraction()!!, 0f)
    }

    @Test fun readsReplaceableServiceAndUpdateSamples() {
        val sample = parseSnapshot(fixture)
        assertEquals(5, sample.services.size)
        assertEquals(1, sample.services.count { it.status == "Failed" })
        assertEquals(7L, sample.updates.available)
        assertEquals(2L, sample.updates.security)
    }

    @Test fun preservesZeroUpdatesAndUnknownServiceState() {
        val sample = parseSnapshot(fixture.replace("\"available\": 7", "\"available\": 0")
            .replace("\"security\": 2", "\"security\": null")
            .replace("\"status\": \"Failed\"", "\"status\": \"unknown\""))
        assertEquals(0L, sample.updates.available)
        assertNull(sample.updates.security)
        assertEquals("Unavailable", sample.services[3].status)
        assertEquals(3, sample.missingCount)
    }

    @Test fun fixtureAgeAndStaleBoundaryAreDeterministic() {
        val sample = parseSnapshot(fixture)
        assertEquals(18L, DemoFreshness.age(sample.collectedAt).toMinutes())
        assertTrue(DemoFreshness.isStale(sample.collectedAt))
        assertFalse(DemoFreshness.isStale(Instant.parse("2026-12-08T14:35:00Z")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownFixtureVersion() {
        parseSnapshot(fixture.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"))
    }

    @Test fun onlyDrawsMeterWithValidNumeratorAndDenominator() {
        assertEquals(0f, MountReading("/", "ext4", 5, 0, null).usedFraction()!!, 0f)
        assertNull(MountReading("/", "ext4", 0, 0, null).usedFraction())
        assertNull(MountReading("/", "ext4", 5, null, null).usedFraction())
    }
}
