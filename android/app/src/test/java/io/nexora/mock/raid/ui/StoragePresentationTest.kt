package io.nexora.mock.raid.ui

import io.nexora.mock.demo.InMemoryDemoRepository
import io.nexora.mock.raid.data.*
import org.junit.Assert.*
import org.junit.Test

class StoragePresentationTest {
    private fun repo() = PersistentRaidRepository("arch", MemoryRaidStore(), development = true)
    @Test fun protectedMemberAndDebugMenus() {
        val r = repo(); val s = r.state.value; val system = s.drive(RaidSeed.SYSTEM)!!
        assertEquals(setOf("SMART short test", "SMART extended test"), driveChoices(r, system, true).map { it.label }.toSet())
        val member = s.drive("drive-red-a")!!
        assertFalse(driveChoices(r, member, false).any { it.op is RaidOperation.InjectFailure })
        assertTrue(driveChoices(r, member, true).any { it.op is RaidOperation.InjectFailure })
        assertFalse(driveChoices(r, member, true).any { (it.op as? RaidOperation.DriveAction)?.action == RaidDriveAction.Format })
        assertFalse(arrayChoices(r, s, s.array(RaidSeed.DATA)!!).any { (it.op as? RaidOperation.ArrayAction)?.action == RaidArrayAction.Delete })
    }
    @Test fun capacityUsesDistinctPhysicalAndLogicalQuantities() {
        val host = InMemoryDemoRepository().state.value; val r = repo().state.value
        val root = raidDriveSpace(host, r, r.drive(RaidSeed.SYSTEM)!!); assertEquals(root.total, root.used!! + root.available!! + root.unallocated + root.unmeasured)
        val candidate = raidDriveSpace(host, r, r.drive("drive-ssd-a")!!); assertEquals(candidate.total, candidate.unallocated); assertNull(candidate.available)
        val member = raidDriveSpace(host, r, r.drive("drive-red-a")!!); assertEquals(0L, member.unallocated); assertNull(member.used)
        val array = raidArraySpace(r.array(RaidSeed.DATA)!!)!!; assertEquals(4 * RaidSeed.TB, array.total); assertEquals(array.total, array.used!! + array.available!!)
    }
}
