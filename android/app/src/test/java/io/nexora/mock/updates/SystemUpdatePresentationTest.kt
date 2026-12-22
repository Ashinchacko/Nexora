package io.nexora.mock.updates

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUpdatePresentationTest {
    private val now = Instant.parse("2026-12-22T14:00:00Z")
    private val base = UpdateSnapshot(emptyList(), null, now, emptyList(), true)
    private val update = UpdatePackage("sample-package", "1.2", "1.3", false, null, emptyList())

    @Test fun overviewDistinguishesAConfirmedEmptyCheckFromStaleOrMissingData() {
        val state = SystemUpdatesState(snapshot = base)
        assertEquals("You're up to date", state.overviewTitle())
        assertEquals("Checking for updates…", state.copy(checking = true).overviewTitle())
        assertEquals("Update status unavailable", state.copy(connection = UpdateConnection.Offline).overviewTitle())
        assertEquals("Update status unavailable", state.copy(checkError = "repository unavailable").overviewTitle())
        assertEquals("Update status unavailable", state.copy(snapshot = null).overviewTitle())
        assertEquals("1 update available", state.copy(snapshot = base.copy(packages = listOf(update))).overviewTitle())
        val stale = state.copy(connection = UpdateConnection.Reconnecting,
            snapshot = base.copy(packages = listOf(update, update.copy(name = "another"))))
        assertEquals("2 updates available", stale.overviewTitle())
    }

    @Test fun recordedHistoryExcludesActiveAndUnfinishedResultsAndKeepsNewestRecord() {
        val latest = UpdateJob("new", UpdateJobStatus.Completed, now.minusSeconds(25), now,
            2, false, 0, "Post-update restore point could not be verified", "Verifying completion")
        val old = latest.copy(id = "old", status = UpdateJobStatus.Failed, finishedAt = now.minusSeconds(1), exitStatus = 1)
        val active = latest.copy(id = "running", status = UpdateJobStatus.Active, finishedAt = null)
        val unconfirmed = latest.copy(id = "unknown", status = UpdateJobStatus.Unknown, finishedAt = null)
        val state = SystemUpdatesState(job = active, history = listOf(old, latest, latest, unconfirmed))
        assertEquals(listOf(latest, old), state.finishedUpdates())
        assertEquals("Completed with a warning", latest.resultLabel)
        assertEquals("Completed successfully", latest.copy(detail = null).resultLabel)
        assertEquals("Update failed", old.resultLabel)
        assertEquals("25s", updateDuration(latest.startedAt, now))
        assertEquals("4m 34s", updateDuration(now.minusSeconds(274), now))
    }

    @Test fun securityNeverTreatsMissingStaleOrUnverifiedAdvisoriesAsClear() {
        assertEquals("Security status unavailable", base.securitySummary().title)
        val zero = base.copy(securityCount = 0, unfixedSecurityCount = 0)
        assertEquals("No security updates reported", zero.securitySummary().title)
        assertEquals("Security status unavailable", zero.copy(securityStale = true).securitySummary().title)
        val warning = zero.copy(unfixedSecurityCount = 2)
        assertTrue(warning.securitySummary().warning)
        assertEquals("2 vulnerable packages have no available fix", warning.securitySummary().title)
        val stale = warning.copy(securityStale = true).securitySummary()
        assertFalse(stale.warning)
        assertTrue(stale.title.endsWith("Last known"))
    }

    @Test fun packageSearchKeepsAllPackagesAndMatchesNamesOrVersions() {
        val packages = List(4096) { update.copy(name = "sample-package-$it", availableVersion = "2.$it") }
        assertEquals(packages, packages.searchUpdates(" "))
        assertEquals(listOf(packages.last()), packages.searchUpdates(" SAMPLE-PACKAGE-4095 "))
        assertEquals(listOf(packages.last()), packages.searchUpdates("2.4095"))
        assertEquals(emptyList<UpdatePackage>(), packages.searchUpdates("absent"))
        assertEquals("Last checked just now", updateCheckedLabel(now.minusSeconds(20), now))
        assertEquals("Last checked 2 minutes ago", updateCheckedLabel(now.minusSeconds(135), now))
    }
}
