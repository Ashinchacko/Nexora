package io.nexora.mock.files.live

import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageFilesystem
import io.nexora.mock.StorageRaid
import io.nexora.mock.StorageUiState
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class SftpFilesPolicyTest {
    @Test
    fun rootHomeAndDataLocationsAreDistinct() {
        assertEquals("/", SftpPathPolicy.resolve("/", ""))
        assertEquals("/etc", SftpPathPolicy.resolve("/", "etc"))
        assertEquals("/srv/users/owner/Pictures", SftpPathPolicy.resolve("/srv/users/owner", "Pictures"))
        assertFalse(SftpPathPolicy.beneath("/home/owner-elsewhere", "/home/owner"))
        assertTrue(SftpPathPolicy.allowed("/home/owner/.config/editor"))
    }

    @Test
    fun rejectsTraversalAndPrivateLocations() {
        listOf("/root", "/proc/self", "/dev/zero", "/etc/shadow", "/etc/sudoers.d/local",
            "/etc/ssh/ssh_host_ed25519_key", "/var/lib/nexora-data/access.db", "/etc/netbird/config.json",
            "/home/owner/.ssh/authorized_keys", "/srv/data/../etc", "/srv//data", "/many\nlines").forEach {
            assertFalse(it, SftpPathPolicy.allowed(it))
        }
        assertFalse(SftpPathPolicy.allowed("/etc/ssh/ssh_host_ed25519_key.pub"))
        assertFalse(SftpPathPolicy.allowed("/home/owner/Project/.ENV.production"))
        assertFalse(SftpPathPolicy.allowed("/home/owner/.local/state/nexora-apps/immich/project/.db-password"))
        assertTrue(SftpPathPolicy.allowed("/etc/os-release"))
        assertThrows(LiveFilesFailure::class.java) { SftpPathPolicy.resolve("/home/owner", "../guest") }
    }

    @Test
    fun manualNavigationUsesMostSpecificLocationAndKeepsLiteralNames() {
        val root = LiveLocation("root", "Root", "/", "", null, null, null, true, true)
        val home = root.copy(id = "home", mountPath = "/home/owner", isHome = true)
        val mount = root.copy(id = "mount", mountPath = "/home/owner/Volume", system = false)
        val locations = listOf(root, home, mount)
        assertEquals(FileTarget("mount", "O'Brien 世界"), SftpPathPolicy.targetFor("/home/owner/Volume/O'Brien 世界/", locations))
        assertEquals(FileTarget("home", "Volume 2"), SftpPathPolicy.targetFor("/home/owner/Volume 2", locations))
        assertEquals(FileTarget("root"), SftpPathPolicy.targetFor("/", locations))
        assertEquals(FileTarget("home", " existing \\name "),
            SftpPathPolicy.targetFor("/home/owner/ existing \\name ", locations))
        assertThrows(LiveFilesFailure::class.java) { SftpPathPolicy.targetFor("/home/owner/../guest", locations) }
        assertThrows(LiveFilesFailure::class.java) { SftpPathPolicy.targetFor("/home/owner/.ssh", locations) }
    }

    @Test
    fun typeSortingRetainsFoldersFirstWithEitherDirection() {
        val folder = LiveEntry("Folder", "Folder", true, 0, 0, "")
        val archive = LiveEntry("z.ArChive", "z.ArChive", false, 0, 0, "")
        val video = LiveEntry("a.Video", "a.Video", false, 0, 0, "")
        val entries = listOf(video, archive, folder)
        assertEquals(listOf(folder, archive, video), sortLiveEntries(entries, FileOrder.Type, false))
        assertEquals(listOf(folder, video, archive), sortLiveEntries(entries, FileOrder.Type, true))
    }

    @Test
    fun buildsReadOnlyVolumesFromFreshStorageInventoryAndDeduplicatesMounts() {
        val pool = StorageDevice(id = "pool", raid = StorageRaid(level = "Btrfs RAID 1"), filesystems = listOf(
            StorageFilesystem(type = "btrfs", mounts = listOf("/Storage/main", "/"), totalBytes = 500,
                usedBytes = 100, label = "General_Storage"),
            StorageFilesystem(type = "btrfs", mounts = listOf("/Storage/main")),
            StorageFilesystem(type = "ext4", mounts = listOf("/Storage/secondary"), label = "Temp_Storage"),
        ))
        val snapshot = StorageUiState(devices = listOf(pool), at = Instant.ofEpochSecond(1))
        val locations = snapshot.mountedLocations()
        assertEquals(listOf("General_Storage", "Temp_Storage"), locations.map { it.name })
        assertEquals(listOf("/Storage/main", "/Storage/secondary"), locations.map { it.mountPath })
        assertEquals("Btrfs RAID 1", locations.first().raid)
        assertTrue(locations.all { it.readOnly })
        assertTrue(snapshot.copy(error = "Unavailable").mountedLocations().isEmpty())
    }
}
