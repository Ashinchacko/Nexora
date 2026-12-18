package io.nexora.mock

import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.files.data.*
import io.nexora.mock.home.*
import io.nexora.mock.raid.data.*
import org.junit.Assert.*
import org.junit.Test

class SharedStorageIntegrationTest {
    private val rs = MemoryRaidStore(); private val fs = MemoryFilesStore()
    private fun profile(id: String = "arch") = ProfileStorage(id, rs, fs, true)
    private fun ProfileStorage.run(op: RaidOperation) { val p = raid.preview(op); val result = raid.dispatch(RaidRequest(op, p.confirmation, p.identityToken)); assertTrue(result.message, result.success) }
    private fun ProfileStorage.act(action: RaidArrayAction) = run(RaidOperation.ArrayAction(RaidSeed.DATA, action))
    private val volume = "/mnt/data"; private val note = "/mnt/data/note.txt"
    @Test fun unmountDeniesEveryAccessPathAndRetainsOnRemount() {
        val p = profile(); val f = p.files
        assertEquals(volume, f.state.value.volumes.single().path)
        assertTrue(f.createFile(volume, "note.txt", "retained payload").success); assertTrue(f.toggleFavorite(note).success); assertTrue(f.open(note).success)
        assertTrue(f.enqueueUpload(volume, "pending.bin", 9_000_000).success); assertTrue(f.enqueueDownload(listOf(volume)).success); assertTrue(f.advance().success)
        val uploadId = f.state.value.transfers.first().id; p.act(RaidArrayAction.Unmount)
        val invisible = f.state.value; assertTrue(invisible.volumes.isEmpty()); assertNull(invisible.entry(note)); assertFalse(note in invisible.favorites); assertFalse(note in invisible.recents); assertTrue(invisible.transfers.isEmpty())
        val alias = "/home/../mnt//data/./note.txt"
        listOf(f.open(alias), f.saveText(alias, "bad"), f.updateMetadata(alias, "x", "x", "000"), f.rename(note, "other"), f.toggleFavorite(alias),
            f.copy(listOf(note), "/home"), f.move(listOf(note), "/home"), f.delete(listOf(note)), f.delete(listOf("/mnt")), f.copy(listOf("/mnt"), "/home"), f.rename("/mnt", "exposed"),
            f.createFolder("/mnt", "data"), f.createFile(volume, "bad.txt"), f.enqueueDownload(listOf(note)), f.enqueueDownload(listOf("/mnt")), f.enqueueUpload(volume, "x", 1), f.retryTransfer(uploadId)).forEach { assertFalse(it.message, it.success) }
        assertTrue(f.advance(60).success); val reboot = profile(); assertNull(reboot.files.state.value.entry(alias)); reboot.act(RaidArrayAction.Mount); val visible = reboot.files.state.value
        assertEquals("retained payload", visible.entry(alias)?.text); assertTrue(note in visible.favorites); assertTrue(note in visible.recents); assertNull(visible.entry("$volume/pending.bin")); assertEquals(TransferStatus.Failed, visible.transfers.single { it.id == uploadId }.status); assertEquals(TransferStatus.Completed, visible.transfers.single { it.direction == TransferDirection.Download }.status)
        assertTrue(reboot.files.retryTransfer(uploadId).success); assertTrue(reboot.files.advance(60).success); assertNotNull(reboot.files.state.value.entry("$volume/pending.bin"))
    }
    @Test fun degradedIsReadableButLostMirrorIsNotAndAnotherProfileIsIndependent() {
        val p = profile(); p.run(RaidOperation.InjectFailure("drive-red-a")); assertTrue(p.files.createFolder(volume, "recovery").success); assertEquals("RAID1 · Degraded", p.files.state.value.volumes.single().detail)
        p.run(RaidOperation.InjectFailure("drive-red-b")); assertTrue(p.files.state.value.volumes.isEmpty()); assertNull(p.files.state.value.entry("$volume/recovery")); assertFalse(p.files.open(volume).success)
        val isolated = profile("another"); assertEquals(volume, isolated.files.state.value.volumes.single().path); assertNull(isolated.files.state.value.entry("$volume/recovery")); assertTrue(isolated.files.createFile(volume, "only-here.txt").success)
    }
    @Test fun deletedArrayContentsCannotBeReattachedByReusingNameOrPath() {
        val p = profile(); assertTrue(p.files.createFile(volume, "note.txt", "private first volume").success); p.act(RaidArrayAction.Unmount); p.act(RaidArrayAction.Stop); p.act(RaidArrayAction.Delete)
        assertNull(p.files.state.value.entry(note)); assertFalse(p.files.createFolder("/mnt", "data").success); assertFalse(p.files.createFolder("/mnt", "array-1").success)
        p.run(RaidOperation.Create("data", RaidLevel.RAID1, listOf("drive-red-a", "drive-red-b"), RaidFilesystem.EXT4, mount = true)); val new = p.files.state.value.volumes.single(); assertNotEquals(volume, new.path); assertNull(p.files.state.value.entry("${new.path}/note.txt")); assertNull(profile().files.state.value.entry(note)); assertTrue(p.files.createFile(new.path, "independent.txt").success)
    }
    @Test fun dashboardCapacityAndRoutesRespectMembershipIncludingSpares() {
        val host = InMemoryDemoRepository().state.value; val p = profile(); val before = dashboardSpaces(host, p.raid.state.value); assertEquals(6, before.size); assertFalse(before.any { it.id == "drive-red-a" || it.id == "drive-red-b" })
        assertEquals(4 * RaidSeed.TB, before.single { it.id == RaidSeed.DATA }.total); assertEquals(RaidSeed.DATA, dashboardSelection(host, p.raid.state.value, before, "sda")!!.id)
        p.run(RaidOperation.AddSpare(RaidSeed.DATA, "drive-hdd-a")); val s = p.raid.state.value; val spaces = dashboardSpaces(host, s); assertEquals(5, spaces.size); assertFalse(spaces.any { it.id == "drive-hdd-a" }); assertEquals(RaidSeed.DATA, dashboardSelection(host, s, spaces, "drive-hdd-a")!!.id)
        val routes = restoreRoutes(listOf("Home", "volume:sda", "array:array-data", "array:unknown"), s.drives.map { it.id }.toSet(), s.arrays.map { it.id }.toSet(), s.drives.associate { it.deviceName to it.id }); assertEquals(listOf("Home", "drive:drive-red-a", "array:array-data", "Storage"), routes)
    }
    @Test fun validVolumeMutationsAndUploadDestinationAreNotBlanketBlocked() {
        val f = profile().files; assertTrue(f.createFolder(volume, "work").success); assertTrue(f.createFile("$volume/work", "hello.txt", "ok").success); assertTrue(f.copy(listOf("$volume/work/hello.txt"), "/home").success); assertTrue(f.rename("$volume/work/hello.txt", "renamed.txt").success); assertTrue(f.updateMetadata("$volume/work/renamed.txt", "alex", "users", "600").success); assertTrue(f.saveText("$volume/work/renamed.txt", "edited").success); assertTrue(f.enqueueUpload("$volume/work", "sample", 2048).success); f.advance(); assertNotNull(f.state.value.entry("$volume/work/sample")); assertTrue(f.delete(listOf("$volume/work")).success)
    }
    @Test fun occupiedLegacyMountPathIsNotAdoptedAsRaidContent() {
        val previous = PersistentFilesRepository("arch", fs); assertTrue(previous.createFolder("/", "mnt").success); assertTrue(previous.createFolder("/mnt", "data").success); assertTrue(previous.createFile(volume, "note.txt", "existing private data").success)
        val p = profile(); assertTrue(p.files.state.value.volumes.isEmpty()); assertFalse(p.files.open(note).success); assertTrue(fs.load("arch")!!.contains("existing private data")); assertTrue(p.files.open("/home").success)
    }
}
