# Storage screens

Home, Hardware and Storage share the authenticated StorageUiState owned by ServerMetrics. The Android shell owns polling, the selected performance ID and stable drill-down routes. The existing Home donut and picker use the selected device’s mounted filesystem total as the denominator. Missing measurements stay unavailable.

- Physical Drives shows server models, configured location or system role, physical capacity, measured temperature, health and actual array membership. Independently attributable filesystem utilization is shown only when measured. RAID Arrays summarizes detected Linux MD and Btrfs arrays with their measured usage. Both lists use Material 3 pull-to-refresh and retain the cached inventory while refreshing.
- Both detail pages show Overview, Capacity, Disk I/O and Drive information. Advanced details opens a separate page with device, partition, filesystem and health sections. Long identifiers are shown on request and can be copied. Capacity uses measured filesystem space and does not display raw member totals. Btrfs I/O uses the selected member and follows a partition’s own I/O ID.
- Drive and array routes use opaque IDs from the current inventory. A removed target falls back to Storage. A saved selection never reuses another device’s samples.
- Queued and running jobs appear above the lists. Terminal results stay in Home → Server tools → Logs → Storage operations, which reads the same durable server report. A freshly verified result from the tracked request refreshes inventory and successful results show a temporary message.
- Initialization, wipe, RAID creation and deletion, standalone removal and scrub use the existing reviewed operation callbacks. Preview storage remains isolated from live operations.

See docs/backend-api.md for timing, units and missing-data semantics.
