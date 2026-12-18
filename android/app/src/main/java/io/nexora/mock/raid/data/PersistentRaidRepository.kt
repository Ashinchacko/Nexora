package io.nexora.mock.raid.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Pure state transitions; only the injected store can persist data. No background workers or device I/O. */
class PersistentRaidRepository(
    private val profileId: String, private val store: RaidStore, private val clock: RaidClock = FixedRaidClock,
    private val development: Boolean = false, private val seed: () -> RaidState = { RaidSeed.state(clock) },
) : RaidRepository {
    companion object { private val transactionLock = Any() }
    private var persisted: String? = null
    private fun restore(raw: String?) = (raw?.let(RaidCodec::decode) ?: seed().also(RaidCodec::validate))
    private fun unreadable() = RaidState(emptyList(), emptyList(), persistenceWarning = "Saved storage state is unreadable; no changes allowed")
    private val mutable = MutableStateFlow(runCatching {
        require(profileId.length in 1..256); persisted = store.load(profileId); restore(persisted)
    }.getOrElse { unreadable() })
    override val state = mutable.asStateFlow()
    override fun preview(operation: RaidOperation) = RaidPolicy.plan(mutable.value, operation, profileId, development)

    // Multiple UI owners for one profile cannot overwrite a newer snapshot with an older one.
    private fun refresh() {
        val raw = store.load(profileId)
        if (raw != persisted) {
            mutable.value = runCatching { restore(raw) }.getOrElse { unreadable() }
            persisted = raw
        }
    }
    private fun publish(next: RaidState) {
        RaidCodec.validate(next); val raw = RaidCodec.encode(next)
        store.save(profileId, raw); persisted = raw; mutable.value = next
    }
    private fun RaidState.log(id: String, msg: String) = copy(logs = (logs + RaidLog(now, id, msg)).takeLast(RaidCodec.MAX_LOGS))
    private fun RaidState.disk(id: String, fn: (RaidDrive) -> RaidDrive) = copy(drives = drives.map { if (it.id == id) fn(it) else it })
    private fun RaidState.update(a: RaidArray) = copy(arrays = arrays.map { if (it.id == a.id) a else it })
    private fun RaidState.job(id: String, kind: RaidJobKind, size: Long): RaidState {
        val duration = when (kind) { RaidJobKind.SmartShort -> 10; RaidJobKind.SmartLong -> 60; RaidJobKind.Rebuild -> 45; else -> 30 }
        val keep = if (jobs.size < RaidCodec.MAX_JOBS) jobs else {
            val archived = jobs.firstOrNull { it.status != RaidJobStatus.Running } ?: error("Job limit reached")
            jobs - archived
        }
        return copy(jobs = keep + RaidJob("job-$nextId", id, kind, size, rateBytesPerSecond = (size / duration).coerceAtLeast(1), message = "$kind in progress"), nextId = nextId + 1)
            .log(id, "$kind started")
    }
    private fun RaidState.replace(a: RaidArray, failed: String, fresh: String) = update(a.copy(
        members = a.members.map { if (it.driveId == failed) it.copy(driveId = fresh, status = RaidMemberStatus.Rebuilding) else it }, spares = a.spares - fresh))
        .job(a.id, RaidJobKind.Rebuild, a.componentBytes)
    private fun mountPath(id: String) = if (id == RaidSeed.DATA) "/mnt/data" else "/mnt/$id"

    override fun dispatch(request: RaidRequest): RaidResult = synchronized(transactionLock) {
        try {
            refresh(); val s = mutable.value; val op = request.operation
            val p = RaidPolicy.plan(s, op, profileId, development)
            if (!p.allowed) return@synchronized RaidResult(false, p.blockers.joinToString("; "))
            if (request.identityToken != p.identityToken) return@synchronized RaidResult(false, "Identity or storage state changed; review again")
            if (request.confirmation != p.confirmation) return@synchronized RaidResult(false, "Enter the exact confirmation: ${p.confirmation}")
            val (next, id) = when (op) {
                is RaidOperation.Create -> {
                    val key = "array-${s.nextId}"
                    val size = op.driveIds.minOf { s.drive(it)!!.capacityBytes }
                    val a = RaidArray(key, op.name, op.level, op.driveIds.mapIndexed { i, d -> RaidMember(d, i) }, size, op.filesystem, mountPath = if (op.mount) mountPath(key) else null)
                    val created = s.copy(arrays = s.arrays + a, nextId = s.nextId + 1)
                    (if (a.level != RaidLevel.RAID0) created.job(key, RaidJobKind.Resync, size) else created) to key
                }
                is RaidOperation.ArrayAction -> {
                    val a = s.array(op.arrayId)!!
                    when (op.action) {
                        RaidArrayAction.Assemble -> s.update(a.copy(assembled = true))
                        RaidArrayAction.Stop -> s.update(a.copy(assembled = false))
                        RaidArrayAction.Mount -> s.update(a.copy(mountPath = mountPath(a.id)))
                        RaidArrayAction.Unmount -> s.update(a.copy(mountPath = null))
                        RaidArrayAction.Check -> s.job(a.id, RaidJobKind.Check, a.componentBytes)
                        RaidArrayAction.Resync -> s.job(a.id, RaidJobKind.Resync, a.componentBytes)
                        RaidArrayAction.Rebuild -> s.replace(a, a.members.first { it.status in setOf(RaidMemberStatus.Missing, RaidMemberStatus.Failed) }.driveId, RaidPolicy.spare(s, a)!!)
                        RaidArrayAction.Delete -> s.copy(arrays = s.arrays - a)
                    } to a.id
                }
                is RaidOperation.Replace -> s.replace(s.array(op.arrayId)!!, op.failedDriveId, op.replacementDriveId) to op.arrayId
                is RaidOperation.AddSpare -> {
                    val a = s.array(op.arrayId)!!; s.update(a.copy(spares = a.spares + op.driveId)) to a.id
                }
                is RaidOperation.RemoveFailed -> {
                    val a = s.array(op.arrayId)!!; s.update(a.copy(members = a.members.map { if (it.driveId == op.driveId) it.copy(status = RaidMemberStatus.Missing) else it })) to a.id
                }
                is RaidOperation.DriveAction -> {
                    val d = s.drive(op.driveId)!!
                    when (op.action) {
                        RaidDriveAction.Prepare -> s.disk(d.id) { it.copy(prepared = true) }
                        RaidDriveAction.ResetMetadata -> s.disk(d.id) { it.copy(prepared = false) }
                        RaidDriveAction.Format -> s.disk(d.id) { it.copy(filesystem = op.filesystem, prepared = false) }
                        RaidDriveAction.Disconnect -> s.disk(d.id) { it.copy(connected = false) }
                        RaidDriveAction.SmartShort -> s.job(d.id, RaidJobKind.SmartShort, d.capacityBytes)
                        RaidDriveAction.SmartLong -> s.job(d.id, RaidJobKind.SmartLong, d.capacityBytes)
                        RaidDriveAction.SecureErase -> s.job(d.id, RaidJobKind.SecureErase, d.capacityBytes)
                    } to d.id
                }
                is RaidOperation.InjectFailure -> {
                    val n = s.disk(op.driveId) { it.copy(health = RaidDriveHealth.Failed, smartSummary = "Simulated member failure") }
                    val failed = n.copy(arrays = n.arrays.map { a -> a.copy(members = a.members.map { if (it.driveId == op.driveId && it.status != RaidMemberStatus.Missing) it.copy(status = RaidMemberStatus.Failed) else it }) })
                    // Immediately stop a job that lost its source pair or rebuilding destination.
                    reconcile(failed, 0) to op.driveId
                }
            }
            publish(next.log(id, "${p.confirmation} · simulated").copy(revision = s.revision + 1))
            RaidResult(true, "${p.confirmation} · simulated")
        } catch (e: Exception) { RaidResult(false, e.message ?: "Could not save storage simulation") }
    }
    private fun reconcile(initial: RaidState, seconds: Long): RaidState {
        var s = initial
        for (j in initial.jobs.filter { it.status == RaidJobStatus.Running }) {
            val a = s.array(j.targetId); val d = s.drive(j.targetId)
            val viable = when (j.kind) {
                RaidJobKind.Rebuild, RaidJobKind.Resync, RaidJobKind.Check -> a != null && a.assembled && s.viable(a) && (j.kind != RaidJobKind.Rebuild || a.members.any { it.status == RaidMemberStatus.Rebuilding && s.drive(it.driveId)?.health == RaidDriveHealth.Healthy })
                RaidJobKind.SecureErase -> d?.connected == true && d.secureEraseSupported && d.health == RaidDriveHealth.Healthy && RaidRules.blockers(s, setOf(d.id)).isEmpty()
                else -> d?.connected == true && d.health != RaidDriveHealth.Failed
            }
            val remaining = j.totalBytes - j.completedBytes
            val delta = if (seconds == 0L) 0L else if (j.rateBytesPerSecond > remaining / seconds) remaining else j.rateBytesPerSecond * seconds
            val done = if (viable) j.completedBytes + delta else j.completedBytes
            val status = when { !viable -> RaidJobStatus.Failed; done == j.totalBytes -> RaidJobStatus.Completed; else -> RaidJobStatus.Running }
            val message = if (!viable) "${j.kind} failed: device or recovery source unavailable" else "${j.kind} ${status.name.lowercase()}"
            val updated = j.copy(completedBytes = done, status = status, message = message)
            s = s.copy(jobs = s.jobs.map { if (it.id == j.id) updated else it })
            if (status != RaidJobStatus.Running) {
                s = s.log(j.targetId, message).copy(revision = s.revision + 1)
                if (j.kind == RaidJobKind.Rebuild && a != null) s = s.update(a.copy(members = a.members.map { if (it.status == RaidMemberStatus.Rebuilding) it.copy(status = if (viable) RaidMemberStatus.Active else RaidMemberStatus.Failed) else it }))
                if (status == RaidJobStatus.Completed && d != null) s = when (j.kind) {
                    RaidJobKind.SmartLong, RaidJobKind.SmartShort -> s.disk(d.id) { it.copy(smartSummary = "${j.kind} passed at ${s.now} (simulated)") }
                    RaidJobKind.SecureErase -> s.disk(d.id) { it.copy(prepared = false, filesystem = RaidFilesystem.Unformatted) }
                    else -> s
                }
            }
        }
        return s
    }
    override fun advance(seconds: Long): RaidResult = synchronized(transactionLock) {
        try {
            require(seconds in 1..86_400) { "Advance one second to one day" }; refresh(); val s = mutable.value
            check(s.persistenceWarning == null) { s.persistenceWarning.orEmpty() }
            if (s.jobs.any { it.status == RaidJobStatus.Running }) publish(reconcile(s.copy(now = s.now + seconds * 1000), seconds))
            RaidResult(true, "Simulation advanced")
        } catch (e: Exception) { RaidResult(false, e.message ?: "Could not save job progress") }
    }
}
