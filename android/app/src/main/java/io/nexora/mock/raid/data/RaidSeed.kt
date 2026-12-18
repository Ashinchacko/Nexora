package io.nexora.mock.raid.data

object RaidSeed {
    const val DATA = "array-data"
    const val SYSTEM = "drive-system"
    const val TB = 1_000_000_000_000L
    fun state(clock: RaidClock = FixedRaidClock): RaidState {
        fun disk(id: String, device: String, model: String, size: Long, kind: RaidDriveKind, removable: Boolean = false) = RaidDrive(
            "drive-$id", "NX-${id.uppercase()}", device, model, size, kind, removable = removable,
            secureEraseSupported = kind == RaidDriveKind.SSD || kind == RaidDriveKind.NVMe)
        val drives = listOf(
            disk("system", "nvme0n1", "Arch system NVMe", 512_000_000_000L, RaidDriveKind.NVMe).copy(system = true, filesystem = RaidFilesystem.EXT4),
            disk("red-a", "sda", "Red Plus 4 TB", 4 * TB, RaidDriveKind.HDD), disk("red-b", "sdd", "Red Plus 4 TB", 4 * TB, RaidDriveKind.HDD),
            disk("ssd-a", "sdb", "SATA SSD 1 TB", TB, RaidDriveKind.SSD), disk("ssd-b", "sde", "SATA SSD 1 TB", TB, RaidDriveKind.SSD),
            disk("hdd-a", "sdf", "Archive HDD 4 TB", 4 * TB, RaidDriveKind.HDD), disk("hdd-b", "sdc", "USB enclosure 4 TB", 4 * TB, RaidDriveKind.USB, true))
        fun node(id: String, label: String, kind: RaidNodeKind, parent: String) = RaidDependency(id, label, kind, setOf(parent))
        return RaidState(drives, listOf(RaidArray(DATA, "data", RaidLevel.RAID1, listOf(RaidMember("drive-red-a", 0), RaidMember("drive-red-b", 1)), 4 * TB, RaidFilesystem.EXT4, mountPath = "/mnt/data")),
            listOf(node("sys-part", "nvme0n1p2", RaidNodeKind.Partition, SYSTEM), node("sys-fs", "System EXT4", RaidNodeKind.Filesystem, "sys-part"),
                node("sys-root", "/", RaidNodeKind.Root, "sys-fs"), node("sys-efi", "EFI system partition", RaidNodeKind.EFI, SYSTEM),
                node("sys-boot", "/boot", RaidNodeKind.Boot, "sys-efi"), node("sys-swap", "Arch swap", RaidNodeKind.Swap, SYSTEM),
                node("sys-service", "Arch host services", RaidNodeKind.Service, "sys-root")), now = clock.nowMillis())
    }
}
