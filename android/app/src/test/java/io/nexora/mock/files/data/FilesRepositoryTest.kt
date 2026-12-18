package io.nexora.mock.files.data

import org.junit.Assert.*
import org.junit.Test

class FilesRepositoryTest {
    private fun repo(store: FilesStore = MemoryFilesStore(), id: String = "demo") = PersistentFilesRepository(id, store)
    @Test fun seedIsHierarchicalAndAllKindsHaveMetadata() {
        val s = repo().state.value
        assertEquals(FileKind.entries.toSet(), s.entries.map { it.kind }.toSet())
        s.entries.filter { it.path != "/" }.forEach { assertTrue(s.entry(it.parentPath)!!.directory) }
        assertTrue(s.entries.filter { it.kind in setOf(FileKind.Image, FileKind.Media, FileKind.Binary, FileKind.Archive) }.all { it.metadata.isNotEmpty() })
        assertTrue(s.children("/home/alex").size >= 4)
    }
    @Test fun pathsAreCanonicalAndCannotEscapeRoot() {
        assertEquals("/home/alex", VirtualPaths.canonical("//home/./alex/Documents/.."))
        for (path in listOf("../../etc", "/../../etc", "/a\\b", "/a\u0000")) assertTrue(runCatching { VirtualPaths.canonical(path) }.isFailure)
        val r = repo(); val original = r.state.value
        for (name in listOf("../bad", "a/b", ".", "..", "a\\b", "\u0000")) assertFalse(r.createFolder("/", name).success)
        assertEquals(original, r.state.value)
        assertTrue(r.createFile("/home/alex/./Documents", "new.txt", "Hello").success)
        assertNotNull(r.state.value.entry("/home/alex/Documents/new.txt"))
    }
    @Test fun multiOperationsAreAtomicAndRejectCollisionsCyclesAndRootChanges() {
        val r = repo(); assertTrue(r.createFolder("/home/alex", "Target").success)
        val original = r.state.value
        assertFalse(r.move(listOf("/home/alex"), "/home/alex/Documents").success)
        assertFalse(r.copy(listOf("/home/alex/Documents"), "/home/alex/Documents").success)
        assertFalse(r.delete(listOf("/")).success)
        assertFalse(r.rename("/", "root").success)
        assertFalse(r.copy(listOf("/home/alex/Documents/notes.txt", "/missing"), "/home/alex/Target").success)
        assertEquals(original, r.state.value)
        assertTrue(r.copy(listOf("/home/alex/Documents/notes.txt"), "/home/alex/Target").success)
        val beforeCollision = r.state.value
        assertFalse(r.copy(listOf("/home/alex/Documents/README.md", "/home/alex/Documents/notes.txt"), "/home/alex/Target").success)
        assertEquals(beforeCollision, r.state.value)
        assertTrue(r.move(listOf("/home/alex/Documents", "/home/alex/Documents/notes.txt"), "/home/alex/Target").success)
        assertNotNull(r.state.value.entry("/home/alex/Target/Documents/notes.txt"))
        assertNull(r.state.value.entry("/home/alex/Documents"))
        assertTrue("/home/alex/Target/Documents" in r.state.value.favorites)
        assertTrue(r.rename("/home/alex/Target/Documents", "Work").success)
        assertTrue(r.state.value.recents.contains("/home/alex/Target/Work/README.md"))
        assertTrue(r.delete(listOf("/home/alex/Target")).success)
        assertFalse(r.state.value.entries.any { it.path.startsWith("/home/alex/Target") })
        assertFalse(r.state.value.favorites.any { it.startsWith("/home/alex/Target") })
    }
    @Test fun permissionsTextFavoritesRecentsPersistPerProfile() {
        val store = MemoryFilesStore(); val r = repo(store)
        val p = "/home/alex/Documents/notes.txt"
        assertTrue(r.saveText(p, "αβ\nNew notes").success)
        assertTrue(r.updateMetadata(p, "root", "wheel", "rw-r-----").success)
        assertEquals("640", r.state.value.entry(p)!!.mode)
        assertEquals("-rw-r-----", r.state.value.entry(p)!!.symbolicMode)
        assertTrue(r.toggleFavorite(p).success); repeat(40) { assertTrue(r.open(p).success) }
        assertEquals(1, r.state.value.recents.count { it == p })
        assertEquals(r.state.value, repo(store).state.value)
        assertNotEquals(r.state.value, repo(store, "other").state.value)
        assertFalse(r.saveText("/home/alex/Pictures/mountain.jpg", "not bytes").success)
        assertFalse(r.updateMetadata(p, "bad owner", "users", "999").success)
        assertFalse(r.saveText(p, "x".repeat(PersistentFilesRepository.MAX_TEXT + 1)).success)
        assertTrue(r.updateMetadata(p, "alex", "users", "0755").success)
    }
    @Test fun deterministicTransferProgressFailureRetryCancelAndUploadCompletion() {
        val a = repo(); val b = repo()
        for (r in listOf(a, b)) {
            assertTrue(r.enqueueUpload("/home/alex/Downloads", "sample.zip", 2097152, 50).success)
            assertTrue(r.advance().success)
            val running = r.state.value.transfers.single()
            assertEquals(TransferStatus.Running, running.status)
            assertEquals(0.25f, running.progress)
            assertEquals(3L, running.remainingSeconds)
            assertTrue(r.advance().success)
            assertEquals(TransferStatus.Failed, r.state.value.transfers.single().status)
            assertNull(r.state.value.entry("/home/alex/Downloads/sample.zip"))
            assertTrue(r.retryTransfer(r.state.value.transfers.single().id).success)
            assertTrue(r.advance(4).success)
            assertEquals(TransferStatus.Completed, r.state.value.transfers.single().status)
            assertEquals(FileKind.Archive, r.state.value.entry("/home/alex/Downloads/sample.zip")!!.kind)
        }
        assertEquals(a.state.value, b.state.value)
        assertTrue(a.enqueueDownload(listOf("/srv/media")).success)
        val id = a.state.value.transfers.last().id
        assertTrue(a.cancelTransfer(id).success)
        assertEquals(TransferStatus.Cancelled, a.state.value.transfers.last().status)
        assertFalse(a.cancelTransfer(id).success)
        assertTrue(a.retryTransfer(id).success); assertTrue(a.advance(86400).success)
        assertEquals(TransferStatus.Completed, a.state.value.transfers.last().status)
        assertFalse(a.retryTransfer(id).success)
    }
    @Test fun queuedTransfersSurviveRestartAndFailSafelyIfDestinationDisappearsOrCollides() {
        val store = MemoryFilesStore(); var r = repo(store)
        assertTrue(r.enqueueUpload("/home/alex/Downloads", "new.txt", 1000000).success)
        assertTrue(r.advance().success); val saved = r.state.value; r = repo(store)
        assertEquals(saved, r.state.value)
        assertTrue(r.createFile("/home/alex/Downloads", "new.txt", "Keep me").success)
        assertTrue(r.advance(5).success)
        assertEquals(TransferStatus.Failed, r.state.value.transfers.single().status)
        assertEquals("Keep me", r.state.value.entry("/home/alex/Downloads/new.txt")!!.text)
        assertTrue(r.enqueueUpload("/home/alex/Downloads", "other.bin", 10).success)
        assertTrue(r.delete(listOf("/home/alex/Downloads")).success); assertTrue(r.advance().success)
        assertEquals(TransferStatus.Failed, r.state.value.transfers.last().status)
    }
    @Test fun malformedAndOversizedStoresFallBackAndStoreFailuresDoNotPublishChanges() {
        val store = MemoryFilesStore(); val seed = repo().state.value
        for (raw in listOf("not json", "{}", FilesCodec.encode(seed).replace("\"version\":1", "\"version\":99"), " ".repeat(PersistentFilesRepository.MAX_SERIALIZED + 1))) {
            store.save("demo", raw); assertEquals(seed, repo(store).state.value)
        }
        store.save("demo", FilesCodec.encode(seed.copy(entries = seed.entries + seed.entries.first())))
        assertEquals(seed, repo(store).state.value)
        val broken = object : FilesStore { override fun load(profileId: String): String? = null; override fun save(profileId: String, value: String) { error("Disk full") } }
        val r = repo(broken); assertFalse(r.createFolder("/", "test").success); assertEquals(seed, r.state.value)
    }
    @Test fun multiSourceNameCollisionAndSerializationCapAreAtomic() {
        val r = repo()
        assertTrue(r.createFolder("/home/alex", "One").success)
        assertTrue(r.createFolder("/home/alex", "Two").success)
        assertTrue(r.createFile("/home/alex/One", "same.txt", "One").success)
        assertTrue(r.createFile("/home/alex/Two", "same.txt", "Two").success)
        val before = r.state.value
        assertFalse(r.move(listOf("/home/alex/One/same.txt", "/home/alex/Two/same.txt"), "/home/alex/Downloads").success)
        assertEquals(before, r.state.value)
        var limitReached = false
        for (i in 0..60) {
            val old = r.state.value
            val result = r.createFile("/home/alex/Documents", "large-$i.txt", "x".repeat(PersistentFilesRepository.MAX_TEXT))
            if (!result.success) { assertEquals(old, r.state.value); limitReached = true; break }
        }
        assertTrue(limitReached)
        assertTrue(FilesCodec.encode(r.state.value).length <= PersistentFilesRepository.MAX_SERIALIZED)
        assertEquals(r.state.value, FilesCodec.decode(FilesCodec.encode(r.state.value)))
    }
    @Test fun transferHistoryAndStateAreBounded() {
        val store = MemoryFilesStore(); val r = repo(store)
        repeat(80) { assertTrue(r.enqueueDownload(listOf("/home/alex/Documents/notes.txt")).success); assertTrue(r.advance().success) }
        assertEquals(PersistentFilesRepository.MAX_TRANSFERS, r.state.value.transfers.size)
        assertTrue(store.load("demo")!!.length <= PersistentFilesRepository.MAX_SERIALIZED)
        assertEquals(r.state.value, repo(store).state.value)
        repeat(10) { assertTrue(r.enqueueUpload("/home/alex/Downloads", "active-$it.zip", 1000000).success) }
        assertFalse(r.enqueueUpload("/home/alex/Downloads", "too-many.zip", 1000000).success)
    }
}
