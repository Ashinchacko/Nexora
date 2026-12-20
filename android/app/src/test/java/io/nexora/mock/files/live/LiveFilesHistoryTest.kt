package io.nexora.mock.files.live

import io.nexora.mock.files.data.FilesStore
import io.nexora.mock.files.data.MemoryFilesStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFilesHistoryTest {
    @Test fun favoritesAndRecentsRoundTripWithoutAffectingAnotherPairingOrPreview() = runBlocking {
        val store = MemoryFilesStore()
        store.save("server-one", "preview")
        val history = LiveFilesHistory("server-one", store)
        val storage = LiveBookmark(FileTarget("pool"), "General Storage", true)
        val file = bookmark("Photos/京都.jpg", directory = false)
        history.toggle(storage)
        history.record(file)
        history.record(storage)
        history.record(file)

        val restarted = LiveFilesHistory("server-one", store)
        assertEquals(LiveHistoryState(listOf(storage), listOf(file, storage)), restarted.state.value)
        assertEquals(LiveHistoryState(), LiveFilesHistory("server-two", store).state.value)
        assertEquals("preview", store.load("server-one"))

        restarted.clearRecent()
        assertEquals(LiveHistoryState(listOf(storage)), LiveFilesHistory("server-one", store).state.value)
        restarted.toggle(storage)
        assertEquals(LiveHistoryState(), LiveFilesHistory("server-one", store).state.value)
    }

    @Test fun renameRemapsTheSelectedSubtreeDeduplicatesAndPreservesOtherPaths() = runBlocking {
        val store = MemoryFilesStore()
        val history = LiveFilesHistory("server", store)
        val source = bookmark("Media/Photos")
        val child = bookmark("Media/Photos/2026/a.jpg", directory = false)
        val collision = bookmark("Media/Family/2026/a.jpg", directory = false)
        val neighbor = bookmark("Media/Photos-old")
        val other = bookmark("Media/Photos", location = "system")
        val original = listOf(source, child, collision, neighbor, other)
        original.forEach {
            history.toggle(it)
            history.record(it)
        }
        val snapshot = history.state.value

        history.rename(source.target, "Family")
        val renamed = listOf(bookmark("Media/Family"), collision, neighbor, other)
        assertEquals(renamed, history.state.value.favorites)
        assertEquals(renamed.reversed(), history.state.value.recent)
        assertEquals(original, snapshot.favorites)
        assertEquals(history.state.value, LiveFilesHistory("server", store).state.value)
    }

    @Test fun recentsAreBoundedAndConcurrentUpdatesDoNotLoseFavorites() = runBlocking {
        val store = MemoryFilesStore()
        val history = LiveFilesHistory("server", store)
        val items = (1..35).map { bookmark("file-$it", directory = false) }
        items.map { item -> async { history.toggle(item) } }.awaitAll()
        items.forEach { history.record(it) }

        val restarted = LiveFilesHistory("server", store)
        assertEquals(items.toSet(), restarted.state.value.favorites.toSet())
        assertEquals(items.takeLast(30).reversed(), restarted.state.value.recent)
    }

    @Test fun failedWriteKeepsThePreviousSnapshotAndCanBeRetried() = runBlocking {
        val store = object : FilesStore {
            var value: String? = null
            var fail = false
            override fun load(profileId: String): String? = value
            override fun save(profileId: String, value: String) {
                check(!fail)
                this.value = value
            }
        }
        val history = LiveFilesHistory("server", store)
        val source = bookmark("Photos")
        history.toggle(source)
        val previous = history.state.value
        store.fail = true
        try {
            history.rename(source.target, "Family")
            error("Expected a history failure")
        } catch (failure: LiveFilesFailure) {
            assertEquals("history_unavailable", failure.code)
        }
        assertSame(previous, history.state.value)
        assertEquals(previous, LiveFilesHistory("server", store).state.value)

        store.fail = false
        history.rename(source.target, "Family")
        assertEquals(listOf(bookmark("Family")), LiveFilesHistory("server", store).state.value.favorites)
    }

    @Test fun corruptAndFutureRecordsFallBackToEmptyAndAreReplacedOnSave() = runBlocking {
        val store = object : FilesStore {
            var value = ""
            override fun load(profileId: String): String = value
            override fun save(profileId: String, value: String) { this.value = value }
        }
        for (value in listOf("invalid", """{"version":2,"favorites":[],"recent":[]}""", "x".repeat(700_000))) {
            store.value = value
            val history = LiveFilesHistory("server", store)
            assertTrue(history.state.value.favorites.isEmpty())
            val bookmark = bookmark("Photos")
            history.toggle(bookmark)
            assertEquals(listOf(bookmark), LiveFilesHistory("server", store).state.value.favorites)
        }
    }

    private fun bookmark(path: String, directory: Boolean = true, location: String = "pool") =
        LiveBookmark(FileTarget(location, path), path.substringAfterLast('/'), directory)
}
