package io.nexora.mock.raid.data

import org.junit.Assert.*
import org.junit.Test

class RaidRepositoryTest {
    private val data = RaidSeed.DATA
    private val ssds = listOf("drive-ssd-a", "drive-ssd-b")
    private val hdds = listOf("drive-hdd-a", "drive-hdd-b")
    private val candidates = ssds + hdds
    private fun repo(s: RaidState = RaidSeed.state(), dev: Boolean = true, store: RaidStore = MemoryRaidStore(), profile: String = "arch") = PersistentRaidRepository(profile, store, development = dev, seed = { s })
    private fun RaidRepository.request(op: RaidOperation) = preview(op).let { RaidRequest(op, it.confirmation, it.identityToken) }
    private fun RaidRepository.run(op: RaidOperation) { val r = dispatch(request(op)); assertTrue(r.message, r.success) }
    private fun RaidRepository.deny(op: RaidOperation) { val before = state.value; assertFalse(preview(op).allowed); assertFalse(dispatch(request(op)).success); assertEquals(before, state.value) }
    private fun arr(id: String, act: RaidArrayAction) = RaidOperation.ArrayAction(id, act)
    private fun disk(id: String, act: RaidDriveAction, fs: RaidFilesystem = RaidFilesystem.Unformatted) = RaidOperation.DriveAction(id, act, fs)
    @Test fun seedAndCapacityRules() {
        val s = RaidSeed.state(); assertEquals(7, s.drives.size); assertEquals(512_000_000_000L, s.drive(RaidSeed.SYSTEM)!!.capacityBytes)
        assertEquals(RaidArrayStatus.Healthy, s.status(s.array(data)!!)); assertTrue(s.mountedAvailable(s.array(data)!!))
        val mix = RaidRules.capacity(RaidLevel.RAID10, listOf(1L, 1L, 4L, 4L)); assertEquals(2L, mix.usableBytes); assertEquals(6L, mix.wastedBytes); assertNotNull(mix.warning)
        assertEquals(1L, RaidRules.capacity(RaidLevel.RAID1, listOf(1, 4, 4)).usableBytes); assertEquals(2L, RaidRules.capacity(RaidLevel.RAID0, listOf(1, 4)).usableBytes)
        for ((lvl, sizes) in listOf(RaidLevel.RAID10 to listOf(1L, 1L, 1L), RaidLevel.RAID10 to List(5) { 1L }, RaidLevel.RAID0 to listOf(1L), RaidLevel.RAID1 to listOf(Long.MAX_VALUE, Long.MAX_VALUE))) assertTrue(runCatching { RaidRules.capacity(lvl, sizes) }.isFailure)
    }
    @Test fun guardsFollowTransitiveDependenciesAndNeverForce() {
        val base = RaidSeed.state(); val target = ssds.first(); val format = disk(target, RaidDriveAction.Format, RaidFilesystem.XFS)
        for (kind in listOf(RaidNodeKind.Root, RaidNodeKind.EFI, RaidNodeKind.System, RaidNodeKind.Boot, RaidNodeKind.Swap, RaidNodeKind.Mount, RaidNodeKind.Service)) {
            val n = listOf(RaidDependency("part", "part", RaidNodeKind.Partition, setOf(target)), RaidDependency("fs", "fs", RaidNodeKind.Filesystem, setOf("part")), RaidDependency("reserved", "reserved", kind, setOf("fs")))
            val r = repo(base.copy(dependencies = base.dependencies + n)); r.deny(format); r.deny(RaidOperation.Create("mirror", RaidLevel.RAID1, ssds))
        }
        for (nodes in listOf(listOf(RaidDependency("bad", "bad", RaidNodeKind.Service, setOf("not-known"))), listOf(RaidDependency("bad", "bad", RaidNodeKind.Unknown)), listOf(RaidDependency("bad", "bad", RaidNodeKind.Partition, resolved = false)), listOf(RaidDependency("a", "a", RaidNodeKind.Partition, setOf("b")), RaidDependency("b", "b", RaidNodeKind.Partition, setOf("a"))))) repo(base.copy(dependencies = nodes)).deny(format)
        val r = repo(); r.deny(disk(RaidSeed.SYSTEM, RaidDriveAction.SecureErase)); r.deny(disk("drive-red-a", RaidDriveAction.Format)); r.deny(arr(data, RaidArrayAction.Stop)); r.deny(arr(data, RaidArrayAction.Delete))
        val service = RaidDependency("media", "Media service", RaidNodeKind.Service, setOf("mount:$data")); repo(base.copy(dependencies = base.dependencies + service)).deny(arr(data, RaidArrayAction.Unmount))
    }
    @Test fun confirmationIdentityAndProfileAreRevalidatedAtDispatch() {
        val store = MemoryRaidStore(); val r = repo(store = store); val op = disk(ssds[0], RaidDriveAction.Format, RaidFilesystem.XFS); val request = r.request(op)
        assertFalse(r.dispatch(request.copy(confirmation = request.confirmation + " ")).success)
        assertFalse(r.dispatch(request.copy(operation = op.copy(filesystem = RaidFilesystem.EXT4))).success)
        assertFalse(repo(profile = "other").dispatch(request).success)
        val changed = r.state.value; store.save("arch", RaidCodec.encode(changed.copy(drives = changed.drives.map { if (it.id == ssds[0]) it.copy(serial = "DIFFERENT") else it })))
        assertFalse(r.dispatch(request).success); assertEquals(RaidFilesystem.Unformatted, r.state.value.drive(ssds[0])!!.filesystem)
        val stale = r.request(op); repo(store = store).run(disk(ssds[1], RaidDriveAction.Prepare)); assertFalse(r.dispatch(stale).success)
        r.run(op); assertEquals(RaidFilesystem.XFS, repo(store = store).state.value.drive(ssds[0])!!.filesystem)
    }
    @Test fun mirrorFailureReplacePersistAndComplete() {
        val store = MemoryRaidStore(); val r = repo(store = store); val seedArray = r.state.value.array(data)!!
        r.run(RaidOperation.InjectFailure("drive-red-a")); assertEquals(RaidArrayStatus.Degraded, r.state.value.status(r.state.value.array(data)!!)); assertTrue(r.state.value.mountedAvailable(r.state.value.array(data)!!))
        r.deny(RaidOperation.Replace(data, "drive-red-a", ssds.first())); r.run(RaidOperation.RemoveFailed(data, "drive-red-a")); r.run(RaidOperation.AddSpare(data, hdds.first()))
        r.run(arr(data, RaidArrayAction.Rebuild)); assertTrue(r.advance(8).success)
        val resumed = repo(store = store); assertEquals(r.state.value, resumed.state.value); val job = resumed.state.value.activeJob(data)!!
        assertTrue(job.completedBytes > 0 && job.etaSeconds!! > 0 && job.progressPercent in 1..99); assertEquals(RaidArrayStatus.Rebuilding, resumed.state.value.status(resumed.state.value.array(data)!!)); assertTrue(resumed.advance(300).success)
        val s = resumed.state.value; val a = s.array(data)!!; assertEquals(RaidArrayStatus.Healthy, s.status(a)); assertTrue(s.mountedAvailable(a)); assertEquals(hdds[0], a.members.first().driveId); assertEquals(seedArray.componentBytes, a.componentBytes); assertTrue(a.spares.isEmpty()); assertTrue(s.logs.any { it.message.contains("completed") })
    }
    @Test fun pairFailuresAreNotACountAndRebuildingCopyIsNotARecoverySource() {
        fun array10(): Pair<PersistentRaidRepository, String> {
            val r = repo(); r.run(RaidOperation.Create("pairs", RaidLevel.RAID10, candidates, RaidFilesystem.EXT4, mount = true)); r.advance(60); return r to r.state.value.arrays.last().id
        }
        val (r, id) = array10(); r.run(RaidOperation.InjectFailure(candidates[0])); r.run(RaidOperation.InjectFailure(candidates[2])); assertTrue(r.state.value.mountedAvailable(r.state.value.array(id)!!))
        r.run(RaidOperation.InjectFailure(candidates[1])); val a = r.state.value.array(id)!!; assertFalse(r.state.value.viable(a)); assertFalse(r.state.value.mountedAvailable(a)); r.deny(arr(id, RaidArrayAction.Resync)); r.deny(arr(id, RaidArrayAction.Rebuild))
        val m = repo(); m.run(RaidOperation.InjectFailure("drive-red-a")); m.run(RaidOperation.Replace(data, "drive-red-a", hdds.first())); m.advance(5); m.run(RaidOperation.InjectFailure("drive-red-b")); val s = m.state.value
        assertEquals(RaidArrayStatus.Failed, s.status(s.array(data)!!)); assertFalse(s.mountedAvailable(s.array(data)!!)); assertEquals(RaidJobStatus.Failed, s.jobs.last().status); assertNull(s.activeJob(data))
    }
    @Test fun stripedArraysRequireAdvancedAndNeverRebuild() {
        val r = repo(); val create = RaidOperation.Create("stripe", RaidLevel.RAID0, ssds, RaidFilesystem.XFS, mount = true); r.deny(create); r.run(create.copy(advanced = true)); val id = r.state.value.arrays.last().id
        r.run(RaidOperation.InjectFailure(ssds[0])); val a = r.state.value.array(id)!!; assertEquals(RaidArrayStatus.Failed, r.state.value.status(a)); assertFalse(r.state.value.mountedAvailable(a)); r.deny(arr(id, RaidArrayAction.Rebuild)); r.deny(arr(id, RaidArrayAction.Resync)); r.deny(RaidOperation.Replace(id, ssds[0], hdds[0])); r.deny(RaidOperation.AddSpare(id, hdds[0])); r.deny(RaidOperation.RemoveFailed(id, ssds[0]))
    }
    @Test fun mountStopAssembleDeleteAndReadOnlyDiscovery() {
        val r = repo(); r.run(arr(data, RaidArrayAction.Unmount)); assertFalse(r.state.value.mountedAvailable(r.state.value.array(data)!!)); r.run(arr(data, RaidArrayAction.Stop)); assertEquals(RaidArrayStatus.Stopped, r.state.value.status(r.state.value.array(data)!!)); r.deny(disk("drive-red-a", RaidDriveAction.Format)); r.run(arr(data, RaidArrayAction.Assemble)); r.run(arr(data, RaidArrayAction.Mount)); assertEquals("/mnt/data", r.state.value.array(data)!!.mountPath)
        r.run(arr(data, RaidArrayAction.Unmount)); r.run(arr(data, RaidArrayAction.Stop)); r.run(arr(data, RaidArrayAction.Delete)); assertNull(r.state.value.array(data)); assertTrue(r.preview(disk("drive-red-a", RaidDriveAction.Prepare)).allowed)
        val base = RaidSeed.state(); val unknown = repo(base.copy(arrays = base.arrays.map { it.copy(level = RaidLevel.Unsupported, discoveredLevel = "RAID6") })); for (a in RaidArrayAction.entries) unknown.deny(arr(data, a)); unknown.deny(RaidOperation.InjectFailure("drive-red-a"))
    }
    @Test fun driveCapabilitiesMetadataOnlyResetAndSmart() {
        val r = repo(); repo(dev = false).deny(RaidOperation.InjectFailure("drive-red-a")); r.deny(disk(ssds[0], RaidDriveAction.Format, RaidFilesystem.ExFAT)); r.deny(disk(ssds[0], RaidDriveAction.Disconnect)); r.deny(disk(hdds[0], RaidDriveAction.SecureErase))
        val usb = hdds[1]; r.run(disk(usb, RaidDriveAction.Format, RaidFilesystem.ExFAT)); r.run(disk(usb, RaidDriveAction.Disconnect)); assertFalse(r.state.value.drive(usb)!!.connected)
        val base = RaidSeed.state(); val prepared = repo(base.copy(drives = base.drives.map { if (it.id == ssds[1]) it.copy(prepared = true, filesystem = RaidFilesystem.XFS) else it })); prepared.run(disk(ssds[1], RaidDriveAction.ResetMetadata)); assertEquals(RaidFilesystem.XFS, prepared.state.value.drive(ssds[1])!!.filesystem)
        r.run(disk(ssds[0], RaidDriveAction.Format, RaidFilesystem.XFS)); r.run(disk(ssds[0], RaidDriveAction.SecureErase)); r.deny(disk(ssds[0], RaidDriveAction.Prepare)); r.advance(90); assertEquals(RaidFilesystem.Unformatted, r.state.value.drive(ssds[0])!!.filesystem)
        r.run(disk(RaidSeed.SYSTEM, RaidDriveAction.SmartShort)); r.advance(15); assertTrue(r.state.value.drive(RaidSeed.SYSTEM)!!.smartSummary.contains("passed"))
    }
    @Test fun corruptionAndStoreFailureDoNotOverwriteOrPublish() {
        val store = MemoryRaidStore(); store.save("arch", "corrupt"); val r = repo(store = store); assertNotNull(r.state.value.persistenceWarning); r.deny(arr(data, RaidArrayAction.Check)); assertEquals("corrupt", store.load("arch"))
        val failing = object: RaidStore { override fun load(profileId: String): String? = null; override fun save(profileId: String, value: String) = error("storage full") }
        val fp = repo(store = failing); val old = fp.state.value; val res = fp.dispatch(fp.request(disk(ssds[0], RaidDriveAction.Prepare))); assertFalse(res.success); assertEquals(old, fp.state.value)
        val b = MemoryRaidStore(); repeat(16) { b.save("p$it", "x") }; assertTrue(runCatching { b.save("p17", "x") }.isFailure)
    }
}
