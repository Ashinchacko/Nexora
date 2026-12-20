package io.nexora.mock.apps.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherRegistryTest {
    private val serverId = "a".repeat(64)
    private val entry = LauncherEntry(
        id = "12345678-1234-1234-1234-123456789abc",
        name = "Photos",
        url = "https://photos.example.test/albums",
        description = "Family library",
    )

    @Test
    fun emptyRegistryHasNoSeededApplications() {
        assertTrue(LauncherCodec.decode(null).isEmpty())
        assertTrue(LauncherCodec.decode(LauncherCodec.encode(emptyList())).isEmpty())
    }

    @Test
    fun validApplicationPreservesItsFullLaunchUrlAndIcon() {
        val saved = entry.copy(
            url = "https://photos.example.test:9443/a%20b?album=family#recent",
            iconKey = "local-icon:$serverId/43215678-1234-1234-1234-123456789abc.png",
        )
        val normalized = normalizedLauncherEntry(saved, serverId)
        assertEquals(saved, normalized)
        assertEquals(listOf(saved), LauncherCodec.decode(LauncherCodec.encode(listOf(saved))))
    }

    @Test
    fun unsafeLaunchTargetsAndBlankNamesAreRejected() {
        listOf(
            "intent://photos.example.test/#Intent;end",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://user:password@photos.example.test/",
            "https://photos.example.test:65536/",
        ).forEach { url ->
            assertNull(url, normalizedLauncherEntry(entry.copy(url = url), serverId))
        }
        assertNull(normalizedLauncherEntry(entry.copy(name = "   "), serverId))
    }

    @Test
    fun customIconsAreBoundToTheSelectedServerAndCannotEscapeTheirDirectory() {
        val ownIcon = "local-icon:$serverId/43215678-1234-1234-1234-123456789abc.png"
        assertNull(normalizedLauncherEntry(entry.copy(iconKey = ownIcon), "b".repeat(64)))
        assertNull(normalizedLauncherEntry(entry.copy(iconKey = "local-icon:$serverId/../photo.png"), serverId))
        assertNull(normalizedLauncherEntry(entry.copy(iconKey = "content://phone/photos/42"), serverId))
    }

    @Test
    fun registryPersistsEditsAndRemovalOnlyForTheSelectedServer() = runBlocking {
        val otherServerId = "b".repeat(64)
        val store = MemoryLauncherStore()
        val registry = LauncherRegistry(store)
        val linked = entry.copy(
            associations = listOf(
                AppAssociation("alice", PodmanKind.Containers, "c".repeat(64), "photo-server"),
                AppAssociation("system", PodmanKind.Services, "photo-worker.service", "Photo worker"),
            ),
        )
        assertTrue(registry.entries(serverId).isEmpty())
        assertTrue(registry.save(serverId, linked))
        assertTrue(registry.save(otherServerId, entry))
        assertEquals(listOf(linked), LauncherRegistry(store).entries(serverId))
        assertEquals(listOf(entry), registry.entries(otherServerId))

        val edited = linked.copy(description = "Shared albums")
        assertTrue(registry.save(serverId, edited))
        assertEquals(listOf(edited), LauncherRegistry(store).entries(serverId))
        assertTrue(registry.remove(serverId, linked.id))
        assertTrue(LauncherRegistry(store).entries(serverId).isEmpty())
        assertEquals(listOf(entry), registry.entries(otherServerId))
    }

    @Test
    fun failedPersistenceReportsFailureAndKeepsTheStoredEntry() = runBlocking {
        val store = MemoryLauncherStore()
        val registry = LauncherRegistry(store)
        assertTrue(registry.save(serverId, entry))
        store.writeAllowed = false
        assertFalse(registry.save(serverId, entry.copy(name = "Renamed")))
        assertFalse(registry.remove(serverId, entry.id))
        assertEquals(listOf(entry), LauncherRegistry(store).entries(serverId))
    }

    private class MemoryLauncherStore : LauncherStore {
        private val snapshots = mutableMapOf<String, String>()
        var writeAllowed = true

        override fun read(serverId: String): String? = snapshots[serverId]

        override fun write(serverId: String, snapshot: String): Boolean {
            if (!writeAllowed) return false
            snapshots[serverId] = snapshot
            return true
        }
    }
}
