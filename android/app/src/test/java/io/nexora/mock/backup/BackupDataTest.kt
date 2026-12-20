package io.nexora.mock.backup

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackupDataTest {
    @Test fun rootReportHidesLiveEntryAndProtectsActiveAndPairedSnapshots() {
        val report = BackupReport.decode(JSONObject("""
            {"status":"active","root":{"filesystem":"btrfs","mount_point":"/"},"upgrade_restore_supported":true,
             "snapshots":[
               {"id":0,"type":"single","active":true,"default":false},
               {"id":1,"type":"single","active":false,"default":false},
               {"id":2,"type":"single","active":false,"default":true},
               {"id":3,"type":"pre","active":false,"default":false,"classification":"pre_update"}]}
        """.trimIndent()))
        assertTrue(report.configured && report.upgradeRestoreSupported)
        assertEquals(listOf(1L, 2L, 3L), report.ui.snapshots.map { it.id })
        assertEquals(listOf(true, false, false), report.ui.snapshots.map { it.canDelete })
        assertEquals("Pre-update", report.ui.snapshots.last().classification)
    }

    @Test fun unsupportedRootDisablesOperationsAndKeepsRealType() {
        val report = BackupReport.decode(JSONObject("""{"status":"unsupported","root":{"filesystem":"ext4"}}"""))
        val state = BackupState(report = report, checked = true, jobs = BackupJobs(null, null, false)).ui
        assertFalse(state.canManage || state.canConfigure)
        assertTrue(state.health.contains("Root filesystem" to "ext4"))
    }

    @Test fun successRequiresRecordedZeroExitAndPayloadPreservesLiteralText() {
        assertFalse(BackupJob("job", "succeeded", "create", 1L, null).success)
        assertTrue(BackupJob("job", "succeeded", "create", 1L, 0).success)
        val operation = BackupOperation.Create("O'Brien — sample", BackupRetention.Important)
        val json = JSONObject(operation.payload().toString(Charsets.UTF_8))
        assertEquals("O'Brien — sample", json.getString("description"))
        assertEquals("important", json.getString("retention"))
    }
}
