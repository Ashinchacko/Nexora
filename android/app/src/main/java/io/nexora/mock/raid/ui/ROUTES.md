# Storage screens

Home, Hardware and Storage share the authenticated StorageUiState owned by ServerMetrics. The Android shell owns polling, the selected performance ID and stable drill-down routes. The existing Home donut and picker use the selected device’s mounted filesystem total as the denominator. Missing measurements stay unavailable.

- Physical Drives shows physical disks with their role, SMART status and measured temperature when available. RAID Arrays summarizes Linux MD and Btrfs arrays.
- Both detail pages show Overview, Capacity, Disk I/O and Drive information. Advanced details starts collapsed and contains technical identifiers, mounts and member details. RAID capacity separates usable space from the raw capacity of verified physical member disks. Btrfs I/O uses the selected member and follows a partition’s own I/O ID.
- Drive and array routes use opaque IDs from the current inventory. A removed target falls back to Storage. A saved selection never reuses another device’s samples.
- Initialization, wipe, RAID creation and deletion, standalone removal and scrub use the existing reviewed operation callbacks. Preview storage remains isolated from live operations.

See docs/backend-api.md for timing, units and missing-data semantics.
