package io.nexora.mock.raid.data

import java.security.MessageDigest

internal object RaidPolicy {
    fun plan(s: RaidState, op: RaidOperation, profile: String, development: Boolean): RaidPreview {
        val reasons = mutableListOf<String>()
        fun need(condition: Boolean, reason: String) { if (!condition) reasons += reason }
        s.persistenceWarning?.let { reasons += it }
        var capacity: RaidCapacity? = null
        fun guard(ids: Set<String>, own: String? = null, mounted: Boolean = false) { reasons += RaidRules.blockers(s, ids, own, mounted) }
        fun disk(id: String): RaidDrive? = s.drive(id).also { need(it != null, "Unknown physical drive: $id") }
        fun free(id: String, ownSpare: RaidArray? = null): RaidDrive? {
            val d = disk(id) ?: return null
            val own = ownSpare?.takeIf { id in it.spares }?.id
            guard(setOf(id), own, own != null)
            need(d.connected && d.health == RaidDriveHealth.Healthy, "Drive offline, failed or health unknown: ${d.serial}")
            need(s.activeJob(id) == null, "Drive has an active job: ${d.serial}")
            need(d.filesystem == RaidFilesystem.Unformatted, "Resetting metadata is not formatting: first confirm clearing ${d.serial}'s filesystem")
            return d
        }
        fun array(id: String, permitMount: Boolean = true): RaidArray? {
            val a = s.array(id)
            need(a != null, "Unknown array: $id")
            if (a != null) {
                need(a.level != RaidLevel.Unsupported, "Unsupported discovered level is read-only")
                val members = (a.members.filterNot { it.status == RaidMemberStatus.Missing }.map { it.driveId } + a.spares).toSet()
                guard(members + id, id, permitMount)
                need(s.activeJob(id) == null && members.none { s.activeJob(it) != null }, "Array or member has an active job")
            }
            return a
        }
        fun recover(a: RaidArray) {
            need(a.level == RaidLevel.RAID1 || a.level == RaidLevel.RAID10, "No redundant copies at this RAID level")
            need(a.assembled && s.viable(a), "No assembled readable copy for every mirror pair")
        }
        val phrase = when (op) {
            is RaidOperation.Create -> {
                need(op.name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,31}")), "Use an array name of 1–32 letters, digits, hyphens or underscores, starting with a letter")
                need(s.arrays.none { it.name.equals(op.name, true) }, "Array name already exists")
                need(s.arrays.size < 32, "Array limit reached")
                need(op.driveIds.size <= 64 && op.driveIds.distinct().size == op.driveIds.size, "Choose distinct physical drives")
                need(op.level != RaidLevel.RAID0 || op.advanced, "RAID0 requires advanced mode; one failure loses the stripe")
                need(op.filesystem != RaidFilesystem.ExFAT, "Array format must be EXT4, XFS or unformatted")
                need(!op.mount || op.filesystem != RaidFilesystem.Unformatted, "Cannot mount an unformatted array")
                val disks = op.driveIds.take(65).mapNotNull { free(it) }
                capacity = runCatching { RaidRules.capacity(op.level, disks.map { it.capacityBytes }) }.onFailure { reasons += it.message ?: "Invalid capacity" }.getOrNull()
                "CREATE ${op.name}"
            }
            is RaidOperation.ArrayAction -> {
                val action = op.action
                val a = array(op.arrayId, action !in setOf(RaidArrayAction.Stop, RaidArrayAction.Delete))
                if (a != null) when (action) {
                    RaidArrayAction.Assemble -> need(!a.assembled && s.viable(a), "Requires stopped array with viable members")
                    RaidArrayAction.Stop -> need(a.assembled && a.mountPath == null, "Unmount before stopping the assembled array")
                    RaidArrayAction.Delete -> need(!a.assembled && a.mountPath == null, "Stop and unmount before deleting metadata")
                    RaidArrayAction.Mount -> need(a.assembled && s.viable(a) && a.filesystem != RaidFilesystem.Unformatted && a.mountPath == null, "Requires readable, formatted, unmounted array")
                    RaidArrayAction.Unmount -> need(a.mountPath != null, "Array is not mounted")
                    RaidArrayAction.Check -> need(a.assembled && s.viable(a), "Check requires a readable assembled array")
                    RaidArrayAction.Resync -> { recover(a); need(a.members.all { it.status == RaidMemberStatus.Active }, "Repair lost members before resync") }
                    RaidArrayAction.Rebuild -> {
                        recover(a)
                        need(a.members.any { it.status == RaidMemberStatus.Failed || it.status == RaidMemberStatus.Missing }, "No failed slot to rebuild")
                        val spare = spare(s, a)
                        need(spare != null, "Add a healthy spare at least as large as the component")
                        if (spare != null) free(spare, a)
                    }
                }
                "${action.name.uppercase()} ${a?.name ?: op.arrayId}"
            }
            is RaidOperation.Replace -> {
                val a = array(op.arrayId); val d = free(op.replacementDriveId, a)
                if (a != null) {
                    recover(a)
                    need(a.members.any { it.driveId == op.failedDriveId && it.status in setOf(RaidMemberStatus.Failed, RaidMemberStatus.Missing) }, "Select an actual failed or missing member")
                    need(d != null && d.capacityBytes >= a.componentBytes, "Replacement is too small")
                    need(op.failedDriveId != op.replacementDriveId, "Replacement must be a different drive")
                }
                "REPLACE ${a?.name ?: op.arrayId} ${d?.serial ?: op.replacementDriveId}"
            }
            is RaidOperation.AddSpare -> {
                val a = array(op.arrayId); val d = free(op.driveId)
                if (a != null) { recover(a); need(d != null && d.capacityBytes >= a.componentBytes, "Spare is too small") }
                "SPARE ${a?.name ?: op.arrayId} ${d?.serial ?: op.driveId}"
            }
            is RaidOperation.RemoveFailed -> {
                val a = array(op.arrayId)
                if (a != null) { need(a.level != RaidLevel.RAID0, "RAID0 cannot remove or replace members"); need(a.members.any { it.driveId == op.driveId && it.status == RaidMemberStatus.Failed }, "Only a failed member can be detached") }
                "REMOVE ${s.drive(op.driveId)?.serial ?: op.driveId}"
            }
            is RaidOperation.DriveAction -> {
                val d = disk(op.driveId)
                if (d != null) {
                    need(d.connected, "Drive is disconnected")
                    need(s.activeJob(d.id) == null && s.arrays.none { a -> (a.members.any { it.driveId == d.id } || d.id in a.spares) && s.activeJob(a.id) != null }, "Drive or array has an active job")
                    val smart = op.action in setOf(RaidDriveAction.SmartShort, RaidDriveAction.SmartLong)
                    if (!smart) guard(setOf(d.id))
                    need(d.health == RaidDriveHealth.Healthy || op.action == RaidDriveAction.Disconnect || smart, "Drive health is not healthy")
                    when (op.action) {
                        RaidDriveAction.Prepare -> need(!d.prepared && d.filesystem == RaidFilesystem.Unformatted, "Preparation requires an unformatted, unprepared drive")
                        RaidDriveAction.ResetMetadata -> need(d.prepared, "No preparation metadata to reset")
                        RaidDriveAction.Format -> need(op.filesystem != RaidFilesystem.ExFAT || d.removable, "exFAT is for removable media only")
                        RaidDriveAction.SecureErase -> need(d.secureEraseSupported, "Secure erase not advertised by this drive")
                        RaidDriveAction.Disconnect -> need(d.removable, "Drive is not removable")
                        else -> Unit
                    }
                }
                "${op.action.name.uppercase()} ${d?.serial ?: op.driveId}"
            }
            is RaidOperation.InjectFailure -> {
                need(development, "Fault injection is available in development mode only")
                val d = disk(op.driveId); val owner = s.arrays.singleOrNull { a -> a.members.any { it.driveId == op.driveId && it.status != RaidMemberStatus.Missing } }
                guard(setOf(op.driveId), owner?.id, owner != null)
                need(owner != null && owner.level != RaidLevel.Unsupported && owner.assembled, "Select a member of an assembled supported array")
                need(d?.connected == true && d.health == RaidDriveHealth.Healthy, "Member is already failed or offline")
                "FAIL ${d?.serial ?: op.driveId}"
            }
        }
        // Bind the reviewed identities, capacities, slots and graph (not ticking progress) to this exact command/profile.
        val digest = MessageDigest.getInstance("SHA-256").digest("$profile|${s.revision}|$op|${s.drives}|${s.arrays}|${s.dependencies}".toByteArray(Charsets.UTF_8))
        val token = buildString(64) { val hex = "0123456789abcdef"; digest.forEach { b -> append(hex[(b.toInt() ushr 4) and 15]); append(hex[b.toInt() and 15]) } }
        return RaidPreview(reasons.isEmpty(), reasons.distinct(), phrase, token, capacity)
    }
    fun spare(s: RaidState, a: RaidArray) = a.spares.firstOrNull { s.drive(it)?.let { d -> d.health == RaidDriveHealth.Healthy && d.connected && d.capacityBytes >= a.componentBytes } == true }
}
