# Read-only storage screens

Home, Hardware and Storage share the authenticated StorageUiState owned by ServerMetrics. The Android shell owns polling, the selected performance ID and stable drill-down routes. The existing Home donut and picker use the selected device’s mounted filesystem total as the denominator. Missing measurements stay unavailable.

- Physical Drives shows disks and supported logical devices. Drive details show identity, backing relationships, health, capacity, I/O and activity. A Btrfs group has no invented block path or aggregate I/O.
- RAID Arrays lists Linux MD arrays. Overview separates usable array capacity from filesystem totals. Drives uses kernel slots and only links known devices. Performance follows one member, including a partition’s distinct I/O ID. Logs uses observed events in the phone time zone.
- Drive and array routes use opaque IDs from the current inventory. A removed target falls back to Storage. A saved selection never reuses another device’s samples.
- Creation and mutation actions remain disabled. The preview repository and its policy code are isolated from monitored storage. They still support unrelated virtual Files, Apps and widget previews.

See docs/backend-api.md for timing, units and missing-data semantics.
