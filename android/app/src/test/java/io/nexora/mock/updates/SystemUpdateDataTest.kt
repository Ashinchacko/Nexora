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
