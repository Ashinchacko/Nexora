package io.nexora.mock.raid.data

import java.math.BigInteger

/** Fail-closed simulation policy. No force flag and no command construction exists. */
object RaidRules {
    fun capacity(level: RaidLevel, sizes: List<Long>): RaidCapacity {
        require(sizes.all { it > 0 }) { "Member capacity must be positive" }
        when (level) {
            RaidLevel.RAID1, RaidLevel.RAID0 -> require(sizes.size >= 2) { "${level.name} requires at least two members" }
            RaidLevel.RAID10 -> require(sizes.size >= 4 && sizes.size % 2 == 0) { "RAID10 requires an even number of at least four members (two-copy pairs)" }
            RaidLevel.Unsupported -> error("Discovered unsupported levels are read-only")
        }
        val smallest = sizes.min()
        val raw = sizes.fold(BigInteger.ZERO) { a, b -> a + BigInteger.valueOf(b) }
        val allocated = BigInteger.valueOf(smallest) * BigInteger.valueOf(sizes.size.toLong())
        val copies = when (level) { RaidLevel.RAID1 -> 1; RaidLevel.RAID10 -> sizes.size / 2; else -> sizes.size }
        val usable = BigInteger.valueOf(smallest) * BigInteger.valueOf(copies.toLong())
        require(raw <= BigInteger.valueOf(Long.MAX_VALUE) && usable <= BigInteger.valueOf(Long.MAX_VALUE)) { "Capacity exceeds supported integer range" }
        val waste = (raw - allocated).toLong()
        return RaidCapacity(usable.toLong(), raw.toLong(), waste, if (waste > 0) "Unequal members: $waste bytes unused beyond the smallest member; redundancy is additional overhead" else null)
    }
    private fun live(s: RaidState, m: RaidMember): Boolean = m.status == RaidMemberStatus.Active && s.drive(m.driveId)?.let { it.connected && it.health == RaidDriveHealth.Healthy } == true
    fun viable(s: RaidState, a: RaidArray): Boolean = when (a.level) {
        RaidLevel.RAID1 -> a.members.any { live(s, it) }
        RaidLevel.RAID10 -> a.members.size >= 4 && a.members.size % 2 == 0 && a.members.groupBy { it.slot / 2 }.values.all { pair -> pair.size == 2 && pair.any { live(s, it) } }
        RaidLevel.RAID0 -> a.members.size >= 2 && a.members.all { live(s, it) }
        RaidLevel.Unsupported -> false
    }
    fun status(s: RaidState, a: RaidArray): RaidArrayStatus = when {
        a.level == RaidLevel.Unsupported -> RaidArrayStatus.Unsupported
        !a.assembled -> RaidArrayStatus.Stopped
        !viable(s, a) -> RaidArrayStatus.Failed
        s.activeJob(a.id)?.kind == RaidJobKind.Rebuild -> RaidArrayStatus.Rebuilding
        s.activeJob(a.id)?.kind == RaidJobKind.Resync -> RaidArrayStatus.Resyncing
        s.activeJob(a.id)?.kind == RaidJobKind.Check -> RaidArrayStatus.Checking
        a.members.any { !live(s, it) } -> RaidArrayStatus.Degraded
        else -> RaidArrayStatus.Healthy
    }
    /** Dynamic array/mount edges cannot be omitted or made stale by a caller. */
    fun topology(s: RaidState): List<RaidDependency> = s.dependencies + s.drives.map {
        RaidDependency(it.id, it.deviceName, if (it.system) RaidNodeKind.System else RaidNodeKind.Drive)
    } + s.arrays.flatMap { a -> listOf(RaidDependency(a.id, a.name, RaidNodeKind.Array,
        (a.members.filter { it.status != RaidMemberStatus.Missing }.map { it.driveId } + a.spares).toSet(), a.assembled)) +
        if (a.mountPath == null) emptyList() else listOf(RaidDependency("mount:${a.id}", a.mountPath, RaidNodeKind.Mount, setOf(a.id))) }

    fun blockers(s: RaidState, targets: Set<String>, allowOwnArray: String? = null, allowMount: Boolean = false): List<String> {
        val nodes = topology(s)
        val ids = nodes.map { it.id }.toSet()
        val problems = mutableListOf<String>()
        if (nodes.map { it.id }.distinct().size != nodes.size || nodes.any { !it.resolved || it.kind == RaidNodeKind.Unknown || it.dependsOn.any { ref -> ref !in ids } }) {
            problems += "Unresolved dependency topology; operation blocked (no force override)"
        }
        // Cycles are unresolved, including cycles not directly touching the selected target.
        val byId = nodes.associateBy { it.id }
        val done = mutableSetOf<String>(); val visiting = mutableSetOf<String>()
        fun cycle(id: String): Boolean {
            if (id in visiting) return true
            if (id in done) return false
            visiting += id
            if (byId[id]?.dependsOn.orEmpty().any { cycle(it) }) return true
            visiting -= id; done += id
            return false
        }
        if (nodes.any { cycle(it.id) }) problems += "Cyclic dependency topology; operation blocked"
        val affected = targets.toMutableSet()
        var changed: Boolean
        do { changed = false; nodes.forEach { if (it.id !in affected && it.dependsOn.any(affected::contains)) { affected += it.id; changed = true } } } while (changed)
        nodes.filter { it.id in affected }.forEach { n ->
            when {
                n.kind in setOf(RaidNodeKind.System, RaidNodeKind.Root, RaidNodeKind.EFI, RaidNodeKind.Boot, RaidNodeKind.Swap) -> problems += "Protected ${n.kind.name.lowercase()}: ${n.label}"
                n.kind == RaidNodeKind.Array && n.id != allowOwnArray -> problems += "Array membership: ${n.label}; detach/delete metadata first"
                n.active && n.kind == RaidNodeKind.Mount && !(allowMount && n.id == "mount:$allowOwnArray") -> problems += "Mounted filesystem: ${n.label}"
                n.active && n.kind == RaidNodeKind.Service -> problems += "Service dependency: ${n.label}"
            }
        }
        return problems.distinct()
    }
}
