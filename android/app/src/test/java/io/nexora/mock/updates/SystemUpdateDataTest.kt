package io.nexora.mock.updates

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUpdateDataTest {
    @Test
    fun staleSecurityAndNewsKeepSeparateTimestampsAndVerifiedLinks() {
        val snapshot = UpdateCheck.decode(JSONObject("""
            {"status":"current","checked_at":"2026-12-19T15:00:00Z","packages":[],
             "security":{"status":"stale","checked_at":"2026-12-19T10:00:00Z","fix_count":1,
               "fixed":[{"name":"a","installed_version":"1","fixed_version":"2","severity":"High",
                 "cves":["CVE-2026-1234"],"advisory_url":"https://security.archlinux.org/AVG-123/"}],
               "unfixed":[{"name":"b","installed_version":"1","cves":["CVE-2026-5555"],
                 "advisory_url":"https://security.archlinux.org@elsewhere.invalid/AVG-123"}],
               "unknown":[{"name":"c","advisory_url":"https://security.archlinux.org/AVG-123?redirect=1"}]},
             "announcements":{"status":"stale","checked_at":"2026-12-19T09:00:00Z","items":[
                {"title":"Manual steps","url":"https://archlinux.org/news/manual/",
                 "requires_review":true,"published_at":"2026-12-18T08:00:00Z"}]}}
        """.trimIndent())).snapshot!!
        assertEquals(1, snapshot.securityCount)
        assertEquals(1, snapshot.unfixedSecurityCount)
        assertEquals("https://security.archlinux.org/AVG-123/", snapshot.fixedVulnerabilities.single().advisoryUrl)
        assertEquals("https://security.archlinux.org/CVE-2026-5555", snapshot.unfixedVulnerabilities.single().advisoryUrl)
        assertNull(snapshot.unknownVulnerabilities.single().advisoryUrl)
        assertEquals(Instant.parse("2026-12-19T10:00:00Z"), snapshot.securityCheckedAt)
        assertEquals(Instant.parse("2026-12-19T09:00:00Z"), snapshot.announcementsCheckedAt)
        assertEquals(Instant.parse("2026-12-18T08:00:00Z"), snapshot.announcements.single().publishedAt)
        assertTrue(snapshot.securityStale)
        assertTrue(snapshot.announcementsStale)
    }

    @Test
    fun repositoryFailureRetainsLastSuccessfulUpdatesAndDoesNotReportCurrent() {
        val check = UpdateCheck.decode(JSONObject("""
            {"status":"repository_unavailable","checked_at":"2026-12-19T12:00:00Z",
             "packages":[{"name":"linux","installed_version":"1","available_version":"2"}],
             "security":{"status":"unavailable","fix_count":0},
             "announcements":{"status":"available","items":[
               {"title":"Arch notice","url":"https://archlinux.org/news/test/","requires_review":true},
               {"title":"Unsafe","url":"https://archlinux.org@elsewhere.invalid/news/test/","requires_review":true}]}}
        """.trimIndent()))
        val snapshot = check.snapshot!!
        assertNotNull(check.error)
        assertFalse(check.checking)
        assertEquals(Instant.parse("2026-12-19T12:00:00Z"), snapshot.checkedAt)
        assertEquals("linux", snapshot.packages.single().name)
        assertNull(snapshot.securityCount)
        assertTrue(snapshot.announcements.single().requiresReview)
    }

    @Test
    fun jobSuccessRequiresRecordedZeroExitStatus() {
        fun decode(exit: String) = UpdateJobs.decode(JSONObject("""
            {"busy":false,"active":null,"history":[{"id":"job","state":"succeeded",
              "started_at_ms":1000,"completed_at_ms":2000,"reboot_recommended":true $exit}]}
        """.trimIndent())).history.single()
        assertEquals(UpdateJobStatus.Unknown, decode("").status)
        assertFalse(decode(""", "exit_status":1""").rebootRecommended)
        val success = decode(""", "exit_status":0""")
        assertEquals(UpdateJobStatus.Completed, success.status)
        assertEquals(Instant.ofEpochMilli(2000), success.finishedAt)
        assertTrue(success.rebootRecommended)
    }
}
