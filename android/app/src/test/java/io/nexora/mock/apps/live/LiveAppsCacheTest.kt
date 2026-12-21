package io.nexora.mock.apps.live

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAppsCacheTest {
    private val launcher = LauncherRegistry(object : LauncherStore {
        override fun read(serverId: String): String? = error("Unexpected launcher read")
        override fun write(serverId: String, snapshot: String): Boolean = error("Unexpected launcher write")
    })
    private val inventory = PodmanRequest.inventory("photos", PodmanKind.Containers)

    @Test(timeout = 5_000)
    fun overlappingLoadsShareOneRequestAndTabReturnsUseCachedData() = runBlocking {
        val awaitingResponse = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val repository = LiveAppsRepository(launcher) { session, request ->
            assertEquals("verified-a", session)
            assertEquals(inventory.path, request.path)
            calls.incrementAndGet()
            awaitingResponse.complete(Unit)
            ready.await()
            JSONObject("""{"items":[{"name":"real server container"}]}""")
        }
        repository.retainOnly("verified-a")
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                repository.load("verified-a", inventory, 30_000, force = true)
            }
            awaitingResponse.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                repository.load("verified-a", inventory, 30_000, force = true)
            }
            ready.complete(Unit)
            assertEquals(first.await(), second.await())
            assertEquals(first.await(), repository.load("verified-a", inventory, 30_000))
            assertEquals(1, calls.get())
        } finally {
            repository.close()
        }
    }

    @Test
    fun failureRetainsLastRealRowsAndReverificationClearsOtherSessionData() = runBlocking {
        var disconnected = false
        val repository = LiveAppsRepository(launcher) { session, _ ->
            check(!disconnected) { "Unavailable" }
            JSONObject().put("session_fixture", session)
        }
        repository.retainOnly("verified-a")
        try {
            val first = repository.load("verified-a", inventory, 30_000)
            disconnected = true
            assertTrue(runCatching {
                repository.load("verified-a", inventory, 30_000, force = true)
            }.isFailure)
            assertEquals(first, repository.cached("verified-a", inventory)?.value)
            repository.retainOnly(null)
            assertNull(repository.cached("verified-a", inventory))
            assertNull(repository.cached("verified-b", inventory))
            disconnected = false
            repository.retainOnly("verified-b")
            assertEquals("verified-b", repository.load("verified-b", inventory, 30_000).getString("session_fixture"))
            assertNull(repository.cached("verified-a", inventory))
        } finally {
            repository.close()
        }
    }

    @Test(timeout = 5_000)
    fun responsesFinishingAfterSignOutCannotRestoreTheOldSessionCache() = runBlocking {
        val oldRequestStarted = CompletableDeferred<Unit>()
        val allowOldResponse = CompletableDeferred<Unit>()
        val repository = LiveAppsRepository(launcher) { session, _ ->
            if (session == "verified-a") withContext(NonCancellable) {
                oldRequestStarted.complete(Unit)
                allowOldResponse.await()
            }
            JSONObject().put("session_fixture", session)
        }
        repository.retainOnly("verified-a")
        try {
            val oldResponse = async {
                runCatching { repository.load("verified-a", inventory, 30_000) }
            }
            oldRequestStarted.await()
            repository.retainOnly(null)
            repository.retainOnly("verified-b")
            allowOldResponse.complete(Unit)
            assertTrue(oldResponse.await().isFailure)
            assertEquals("verified-b", repository.load("verified-b", inventory, 30_000).getString("session_fixture"))
            assertNull(repository.cached("verified-a", inventory))
        } finally {
            allowOldResponse.complete(Unit)
            repository.close()
        }
    }

    @Test
    fun logsAreTransientAndManagementRequestsAreFixedAndContextScoped() = runBlocking {
        val logRequest = PodmanRequest.logs("photos", PodmanKind.Containers, "a".repeat(64))
        val repository = LiveAppsRepository(launcher) { _, _ -> JSONObject().put("fixture", "log line") }
        repository.retainOnly("verified-a")
        try {
            assertFalse(logRequest.post)
            assertEquals("log line", repository.transient("verified-a", logRequest).getString("fixture"))
            assertNull(repository.cached("verified-a", logRequest))
            val update = PodmanRequest.apply("photos", "a".repeat(64))
            assertTrue(update.post)
            assertEquals("podman/updates/apply?context=photos&id=${"a".repeat(64)}", update.path)
            assertTrue(runCatching { PodmanRequest.inventory("photos&context=system", PodmanKind.Containers) }.isFailure)
            assertTrue(runCatching { PodmanRequest.apply("photos", "--all") }.isFailure)
            assertTrue(runCatching { repository.load("verified-a", update, 30_000) }.isFailure)
        } finally {
            repository.close()
        }
    }

    @Test
    fun newResourceOperationsUseFixedPathsAndAValidatedBody() {
        val create = PodmanRequest.resourceInput("photos", PodmanResourceInput.CreateVolume, "photos-data")
        assertEquals("podman/volumes/create?context=photos", create.path)
        assertEquals("photos-data", create.body?.getString("value"))
        val paused = PodmanRequest.action("photos", PodmanKind.Containers, "a".repeat(64), PodmanAction.Pause)
        assertEquals("podman/containers/${"a".repeat(64)}/pause?context=photos", paused.path)
        assertTrue(runCatching { PodmanRequest.resourceInput("photos", PodmanResourceInput.CreateVolume, "../outside") }.isFailure)
        assertTrue(runCatching { PodmanRequest.action("photos", PodmanKind.Volumes, "photos-data", PodmanAction.Pause) }.isFailure)
    }

    @Test
    fun completedJobInvalidatesOnlyItsContextAndOnlyOnce() = runBlocking {
        val other = PodmanRequest.inventory("system", PodmanKind.Containers)
        val updates = PodmanRequest.updates("photos")
        val repository = LiveAppsRepository(launcher) { _, request ->
            if (request.path == updates.path) JSONObject("""{"jobs":[{"id":"job","context":"photos","state":"completed"}]}""")
            else JSONObject("""{"items":[]}""")
        }
        repository.retainOnly("verified-a")
        try {
            repository.load("verified-a", inventory, 30_000)
            repository.load("verified-a", other, 30_000)
            repository.load("verified-a", updates, 0)
            assertNull(repository.cached("verified-a", inventory))
            assertTrue(repository.cached("verified-a", other) != null)
            assertEquals(1, repository.inventoryRevision.value)
            repository.load("verified-a", updates, 0, force = true)
            assertEquals(1, repository.inventoryRevision.value)
        } finally {
            repository.close()
        }
    }
}
