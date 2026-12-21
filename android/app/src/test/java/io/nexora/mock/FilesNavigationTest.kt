package io.nexora.mock

import io.nexora.mock.home.DashGlyph
import org.junit.Assert.assertEquals
import org.junit.Test

class FilesNavigationTest {
    @Test fun fiveTabsIncludeFilesBetweenSystemAndTerminal() {
        assertEquals(listOf("Home", "Apps", "System", "Files", "Terminal"), Destination.entries.map { it.name })
        assertEquals(DashGlyph.Files, Destination.Files.glyph)
    }

    @Test fun restoresPhysicalDrivesAndCollapsesObsoleteStorageDetails() {
        val drives = setOf("sda", "nvme0n1")
        assertEquals(listOf("Home", "Storage", "drive:sda"), restoreRoutes(listOf("Home", "Storage", "volume:sda"), drives))
        assertEquals(listOf("Home", "Storage"), restoreRoutes(listOf("Home", "Storage", "volume:sda1", "filesystem:old", "mount:/lost"), drives))
        assertEquals(listOf("Home", "Settings"), restoreRoutes(listOf("Home", "More"), drives))
        assertEquals(listOf("Home"), restoreRoutes(emptyList(), drives))
        val services = listOf("Home", "Failed services", "unit:backup.service")
        assertEquals(services, restoreRoutes(services, drives))
    }

    @Test fun restoresRemovedDemoScreensToLiveDestinationsWhileInventoryLoads() {
        val saved = listOf("Home", "Storage demo", "drive:cached", "Certificates demo")
        assertEquals(
            listOf("Home", "Storage", "drive:cached", "Certificates"),
            restoreRoutes(saved, emptySet(), inventoryReady = false),
        )
    }
}
