package io.nexora.mock.backup

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackgroundBackupTest {
    private val id = "a".repeat(32)

    private fun reply(job: JSONObject?) = JSONObject().put("protocol", 1)
        .put("job", job ?: JSONObject.NULL).put("error", JSONObject.NULL)

    private fun job(operation: String, status: String) = JSONObject()
        .put("id", id).put("operation", operation).put("status", status)

    @Test fun rootCompletionRequiresTheExactRequestAndARealSnapshotId() {
        val result = job("create", "succeeded").put("finished_at_ms", 200L)
        assertFalse(BackgroundBackupStatus.decode(reply(result), id).job!!.success)
        result.put("snapshot_id", 42)
        val verified = BackgroundBackupStatus.decode(reply(result), id).job!!
        assertTrue(verified.success)
        assertEquals("Restore point #42 verified.", verified.detail)
        assertThrows(IllegalArgumentException::class.java) {
            BackgroundBackupStatus.decode(reply(result), "b".repeat(32))
        }
    }

    @Test fun offlineProgressKeepsTheLastObservedStageAndFinishedFailureAllowsRetry() {
        val report = BackupReport.decode(JSONObject("""{"status":"disabled","root_config_verified":true}"""))
        val running = BackgroundBackupStatus.decode(reply(job("create", "running").put("stage", "verifying")), id).job
        val state = BackupState(report = report, backgroundReady = true, backgroundJob = running)
        assertEquals("Verifying", state.ui.backgroundStatus)
        assertFalse(state.ui.canCreateSnapshot)
        val offline = state.copy(waitingForServer = true, backgroundReady = false)
        assertEquals("Waiting for connection", offline.ui.backgroundStatus)
        assertEquals("Verifying", offline.ui.backgroundJob?.label)
        val failed = BackgroundBackupStatus.decode(reply(job("create", "failed").put("error", "Snapper failed.")), id).job
        val connected = state.copy(backgroundJob = failed, jobs = BackupJobs(
            BackupJob("old", "unknown", "create", null, null), null, false))
        assertEquals("Snapper failed.", connected.ui.backgroundJob?.detail)
        assertTrue(connected.ui.canCreateSnapshot)
    }

    @Test fun onlyManualCreationUsesTheBackgroundAuthorization() {
        assertTrue(BackupOperation.Create("Before upgrade", BackupRetention.Important).backgroundCreation)
        assertTrue(BackupOperation.RegisteredJob("replica", verify = false).backgroundCreation)
        assertTrue(BackupOperation.RunSources(listOf("folder", "immich-database")).backgroundCreation)
        assertFalse(BackupOperation.RegisteredJob("replica", verify = true).backgroundCreation)
        assertFalse(BackupOperation.ApplyRegisteredSettings("folder", null).backgroundCreation)
        assertNull(BackgroundBackupStatus.decode(reply(null), id).job)
    }
}
