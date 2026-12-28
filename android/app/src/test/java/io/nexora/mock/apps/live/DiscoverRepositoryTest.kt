package io.nexora.mock.apps.live

import io.nexora.mock.ssh.discoverStorageAuthorizationCommand
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverRepositoryTest {
    @Test fun operationLabelsFollowThePersistedActionEvenWhenTheStageIsShared() {
        val payload = JSONObject().put("ok", true).put("state", "running").put("stage", "health")
        for ((operation, label) in mapOf("install" to "Installing", "start" to "Starting", "stop" to "Stopping",
            "restart" to "Restarting", "update" to "Updating", "remove" to "Removing",
            "restore" to "Restoring", "delete" to "Deleting")) {
            assertEquals(label, DiscoverSnapshot.decode(payload.put("operation", operation)).lifecycleLabel)
        }
        payload.remove("operation")
        assertEquals("Stopping", DiscoverSnapshot.decode(payload.put("stage", "stop")).lifecycleLabel)
        assertEquals("In progress", DiscoverSnapshot.decode(payload.put("stage", "health")).lifecycleLabel)
    }

    @Test fun serverRechecksPortConflictsAndDeleteRequiresServerSupport() {
        val payload = JSONObject().put("ok", true).put("state", "stopped").put("jobId", "deployment")
        assertFalse(DiscoverOperation.Delete.applicable(DiscoverSnapshot.decode(payload)))
        payload.put("canDelete", true).put("startBlocked", "The web port is busy.")
        val occupied = DiscoverSnapshot.decode(payload)
        assertTrue(DiscoverOperation.Delete.applicable(occupied))
        assertTrue(DiscoverOperation.Start.applicable(occupied))
        val deleted = DiscoverSnapshot.decode(payload.put("state", "deleted").put("url", "https://example.test"))
        assertTrue(DiscoverOperation.Start.applicable(deleted))
        assertFalse(DiscoverOperation.Delete.applicable(deleted))
        assertNull(deleted.url)
    }

    @Test fun releaseNotesUseOnlyAVerifiedLookingCatalogVersionOnTheOfficialRepository() {
        val snapshot = DiscoverSnapshot.decode(JSONObject().put("catalogVersion", "v4.1.0"))
        assertEquals("https://github.com/immich-app/immich/releases/tag/v4.1.0", immichReleaseUrl(snapshot.catalogVersion!!))
        assertEquals("v4.10.0", newerImmichCatalogVersion("v4.2.0", "v4.10.0"))
        assertNull(newerImmichCatalogVersion("v4.10.0", "v4.2.0"))
        assertNull(immichReleaseUrl("v4.1.0?redirect=elsewhere"))
        assertNull(DiscoverSnapshot.decode(JSONObject().put("catalogVersion", "https://elsewhere.test")).catalogVersion)
    }

    @Test fun releaseStatusKeepsCheckFailureSeparateFromCurrent() {
        val payload = JSONObject().put("ok", true).put("state", "current").put("version", "v4.0.1")
            .put("url", "https://github.com/immich-app/immich/releases/tag/v4.0.1")
        assertEquals("current", DiscoverRelease.decode(payload).state)
        payload.put("url", "https://elsewhere.test/v4.0.1")
        assertEquals("unavailable", DiscoverRelease.decode(payload).state)
        payload.put("state", "unavailable").put("message", "Cannot reach GitHub.")
        assertEquals("Cannot reach GitHub.", DiscoverRelease.decode(payload).message)
        val oldHelper = JSONObject().put("ok", false).put("message", "Unknown action or deployment.")
        assertTrue(DiscoverRelease.decode(oldHelper).message.orEmpty().contains("older Discover helper"))
    }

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

    @Test fun sendsOnlyTheSelectedDriveForPreviewAndInstallation() {
        val id = "a".repeat(64)
        val other = "b".repeat(64)
        val main = DiscoverMount(id, "/Storage/main", "General", "btrfs", 100, true, "RAID 1", "pair")
        val network = DiscoverMount(other, "/net/photos", "Shares", "nfs", 100, false, "", "")
        val mounts = listOf(main, network)
        val setup = ImmichSetup(id)
        assertTrue(setup.validFor(mounts))
        assertFalse(ImmichSetup(other).validFor(mounts))
        assertFalse(ImmichSetup("unexpected").validFor(mounts))
        for (action in listOf("preflight", "install")) {
            val wire = setup.encode(action)
            assertEquals(setOf("action", "drive"), wire.keys().asSequence().toSet())
            assertEquals(id, wire.getString("drive"))
        }
    }

    @Test fun decodesObservedPortAndGeneratedMountLocation() {
        val response = DiscoverSnapshot.decode(JSONObject("""{
            "ok": true, "state": "idle", "config": {"port": 2284},
            "installPath": "/Storage/main/data/Applications/Immich",
            "mounts": [{"id":"drive", "path":"/Storage/main", "name":"General", "database":true,
                "installPath":"/Storage/main/data/Applications/Immich", "ssd":false}]
        }"""))
        assertEquals(2284, response.port)
        assertEquals("/Storage/main/data/Applications/Immich", response.installPath)
        assertEquals(response.installPath, response.mounts.single().installPath)
        assertEquals(false, response.mounts.single().ssd)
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
        val accepted = repository.install(ImmichSetup("a".repeat(64)))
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
    @Test fun cancellationReconcilesAfterConnectionLossUsingOnlyStatus() = runBlocking {
        val job = "aa".repeat(16)
        val commands = mutableListOf<JSONObject>()
        val repository = DiscoverRepository { command ->
            commands += command
            when (commands.size) {
                1 -> JSONObject().put("ok", true).put("state", "running")
                    .put("jobId", job).put("canCancel", true).put("operation", "install")
                2 -> throw IOException("Connection dropped after submission")
                else -> JSONObject().put("ok", true).put("state", "cancelled").put("jobId", job)
            }
        }
        val active = repository.status()
        assertTrue(active.canCancel)
        assertTrue(runCatching { repository.cancel(active) }.isFailure)
        assertEquals(job, repository.pendingCancellation())
        assertEquals(active, repository.cached())
        val cancelled = repository.status()
        assertEquals(DiscoverState.Cancelled, cancelled.state)
        assertTrue(cancelled.state.installable)
        assertNull(repository.pendingCancellation())
        assertEquals(listOf("status", "cancel", "status"), commands.map { it.getString("action") })
        assertEquals(setOf("action", "jobId"), commands[1].keys().asSequence().toSet())
        assertEquals(job, commands[1].getString("jobId"))
    }

    @Test fun cancellingReceiptOverridesOperationLabelAndCleanupFailureBlocksInstall() {
        val receipt = JSONObject().put("ok", true).put("state", "cancelling").put("operation", "install")
        val cancelling = DiscoverSnapshot.decode(receipt)
        assertTrue(cancelling.state.installing)
        assertEquals("Cancelling installation", cancelling.lifecycleLabel)
        assertFalse(cancelling.state.installable)
        val cleanupFailed = DiscoverSnapshot.decode(receipt.put("state", "cleanup_failed").put("canCancel", true))
        assertEquals(DiscoverState.CleanupFailed, cleanupFailed.state)
        assertTrue(cleanupFailed.canCancel)
        assertFalse(cleanupFailed.state.installable)
    }

    @Test fun preparesOnlyTheBackendFlaggedDrive() = runBlocking {
        val drive = "aa".repeat(32)
        val other = "bb".repeat(32)
        val prepared = mutableListOf<String>()
        val repository = DiscoverRepository(authorizeStorage = { id, _ -> prepared += id }) {
            JSONObject("""{"ok":true,"state":"idle","mounts":[
                {"id":"$drive","path":"/srv/storage","database":true,"needsStorageAccess":true},
                {"id":"$other","path":"/srv/other","database":true,"needsStorageAccess":false}
            ]}""")
        }
        assertTrue(runCatching { repository.prepareStorage(ImmichSetup(drive)) { null } }.isFailure)
        repository.status()
        repository.prepareStorage(ImmichSetup(drive)) { null }
        assertTrue(runCatching { repository.prepareStorage(ImmichSetup(other)) { null } }.isFailure)
        assertEquals(listOf(drive), prepared)
    }

    @Test fun installationProgressRequiresVerifiedReadinessForCompletion() {
        val id = "ab".repeat(16)
        val response = JSONObject().put("ok", true).put("state", "running").put("operationId", id)
            .put("progress", JSONObject().put("percent", 100).put("downloadedBytes", 15).put("totalBytes", 20))
        val active = DiscoverSnapshot.decode(response)
        assertEquals(99, active.progress)
        assertEquals(id, active.operationId)
        assertEquals(15L, active.downloadedBytes)
        assertEquals(20L, active.totalBytes)
        assertEquals(100, DiscoverSnapshot.decode(response.put("state", "access_required")).progress)
        assertEquals(null, DiscoverSnapshot.decode(JSONObject().put("state", "running")).progress)
    }

    @Test fun storageAuthorizationAcceptsOnlyTheFixedHelperAndVerifiedDriveId() {
        val drive = "aa".repeat(32)
        val prompt = "[NEXORA_SUDO_${"bb".repeat(16)}]"
        assertEquals("/usr/bin/sudo -k -S -p '$prompt' -- /usr/local/libexec/nexora-app-storage $drive",
            discoverStorageAuthorizationCommand(drive, prompt))
        assertTrue(runCatching { discoverStorageAuthorizationCommand("$drive;id", prompt) }.isFailure)
        assertTrue(runCatching { discoverStorageAuthorizationCommand(drive, "unsafe'") }.isFailure)
    }

}
