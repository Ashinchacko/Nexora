package io.nexora.mock.apps.live

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverRepositoryTest {
    @Test fun verifiesOpenActionOnlyForApprovedReadySnapshot() {
        val ready = JSONObject()
            .put("ok", true).put("state", "ready").put("jobId", "immich-1")
            .put("url", "https://photos.example.test")
        assertEquals("https://photos.example.test", DiscoverSnapshot.decode(ready).url)
        for (unsafe in listOf("http://photos.example.test", "https://user@photos.example.test",
            "https://photos.example.test/?token=123", "https://photos.example.test/#frag", "https:/invalid",
            "https://photos.example.test:70000")) {
            assertNull(DiscoverSnapshot.decode(ready.put("url", unsafe)).url)
        }
        ready.put("url", "https://photos.example.test")
        assertNull(DiscoverSnapshot.decode(ready.put("state", "stopped")).url)
        assertNull(DiscoverSnapshot.decode(ready.put("state", "ready").put("ok", false)).url)
    }

    @Test fun validatesSelectedFoldersAndDatabaseEligibility() {
        val main = DiscoverMount("main", "/Storage/main", "General", "btrfs", 100, true, "RAID 1", "pair")
        val user = DiscoverMount("home", "/home/alex", "Home", "ext4", 100, true, "", "system")
        val network = DiscoverMount("share", "/net/photos", "Shares", "nfs", 100, false, "", "")
        val mounts = listOf(main, user, network)
        val setup = ImmichSetup("main", "home", mediaPath = "/Storage/main/Photos")
        assertTrue(setup.validFor(mounts))
        assertFalse(setup.copy(database = "share").validFor(mounts))
        assertFalse(setup.copy(mediaPath = "/Storage/main-other").validFor(mounts))
        assertFalse(setup.copy(mediaPath = "/Storage/main/../private").validFor(mounts))
        assertFalse(setup.copy(port = 90000).validFor(mounts))
    }

    @Test fun setupDoesNotSendServerBackupFields() {
        val setup = ImmichSetup("one", "two").encode("install")
        for (field in listOf("backup", "backupPath", "backupEnabled", "backupFrequency", "retention")) {
            assertFalse(setup.has(field))
        }
        assertEquals("one", setup.getString("media"))
        assertEquals("two", setup.getString("database"))
    }

    @Test fun decodesPersistedJobLogsAndUnmanagedDeployment() {
        val response = DiscoverSnapshot.decode(JSONObject("""{
            "ok": true, "state": "unmanaged", "version": "v4.0.0",
            "backupAt": 1797782400, "backupMessage": "Database dump verified.",
            "logs": [{"stage": "health", "message": "Checking Immich.", "updatedAt": 1797782500}]
        }"""))
        assertEquals(DiscoverState.Unmanaged, response.state)
        assertNull(response.url)
        assertEquals(listOf(DiscoverLog("health", "Checking Immich.", 1797782500L)), response.log)
    }

    @Test fun preservesAcceptedProgressAcrossConnectionFailureAndDoesNotReplayMutation() = runBlocking {
        val requests = mutableListOf<String>()
        val repository = DiscoverRepository { request ->
            val action = request.getString("action")
            requests += action
            when (requests.size) {
                1 -> JSONObject().put("ok", true).put("state", "queued").put("jobId", "immich-1")
                2 -> throw IOException("offline")
                else -> JSONObject().put("ok", true).put("state", "ready")
                    .put("jobId", "immich-1").put("url", "https://photos.example.test")
            }
        }
        val accepted = repository.install(ImmichSetup("one", "two"))
        assertTrue(accepted.state.installing)
        assertTrue(runCatching { repository.status() }.isFailure)
        assertEquals(accepted, repository.cached())
        val available = repository.status()
        assertEquals(accepted.jobId, available.jobId)
        assertEquals(DiscoverState.Ready, available.state)
        assertEquals(listOf("install", "status", "status"), requests)
    }

    @Test fun sendsValidatedOperationWithObservedJobIdentity() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val stopped = JSONObject().put("ok", true).put("state", "stopped").put("jobId", "immich-12")
        val repository = DiscoverRepository { request -> requests += request; stopped }
        val snapshot = repository.status()
        assertTrue(runCatching { repository.operate(DiscoverOperation.Restart, snapshot) }.isFailure)
        repository.operate(DiscoverOperation.Start, snapshot)
        assertEquals(listOf("status", "start"), requests.map { it.getString("action") })
        assertEquals("immich-12", requests.last().getString("jobId"))
    }
}
