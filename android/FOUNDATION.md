# Android architecture and compatibility

The application ID is `io.nexora.mock`. `MainActivity` injects `InMemoryDemoRepository`, `BundledSnapshotSource`, the legacy `DemoProfileStore`, `DisplayPreferenceStore` and the app-private `PreferencesFilesStore` through `ViewModelProvider`. The host simulation advances every five foreground seconds. The ViewModel also owns one `PersistentFilesRepository` per stable profile ID, lazily decoded on `Dispatchers.IO`. A separate `FilesTransferClock` above the routes advances active virtual transfers once per second while STARTED, even on another tab; background time is not simulated. Configuration changes retain the ViewModel. No external worker or host connection is used.

`NexoraApp` provides Home, Apps, System, Files and Terminal. Its compact top menu links to settings and maintenance; the host selector remains independent. Home resource selection, physical-drive cycling/picking and range/NIC changes use callbacks. Profile-scoped route state preserves Back to failed-service results and drive details. Legacy `volume:` drive routes map to `drive:`; unsupported partition/filesystem/mount details fall back to Storage. Both Files entry points select the same workspace. File previews follow visit history; an editor uses a modal window with an unsaved-changes guard.

## Profile compatibility

The private `demo_server` SharedPreferences file retains `display_name`, `address` and additive `profile_id`. A nonblank legacy name without an ID reads with the deterministic `bundled-demo` identity. Saving a rename or editing the address preserves that identity. A blank/missing name still triggers local setup. The address is a label, not a connection endpoint. One local profile is exposed: the host selector does not imply multiple saved servers.

Display choices are isolated in `demo_ui_preferences`. Storage selection (`storage`), network interface (`nic`), chart range (`range`) and appearance (`theme`) are four separate keys prefixed with the stable profile ID and its length. No key is based on the editable name. Unsupported range/appearance values return safe defaults. Persistence stores no commands, credentials, journal or simulated host actions. Restoring a saved selection whose resource no longer exists falls back to an available resource in the picker. DataStore migration is deferred; any future migration must preserve the legacy keys and verify failure/restart handling.

## Legacy snapshot and data semantics

The bundled fixture and parser are unchanged. Top menu → Bundled snapshot retains the `Loading`, `Unavailable` with retry, and `Ready` paths, with fixture I/O on `Dispatchers.IO`; cancellation is not converted to a load error. Staleness compares the fixture timestamp with its fixed demo reference clock, not device time. Reloading does not tick or reset the in-memory simulation.

In the simulation, null is missing; zero is a valid reading. CPU load averages are synthetic runnable/uninterruptible task counts, separate from CPU utilization. RAM accounting separates application/kernel use, cache, buffers and free memory. Filesystem available, physical unallocated and unmeasured capacity have distinct meanings. History and journal growth are bounded. Host telemetry and host actions start from a reproducible seed on process recreation. File edits, favorites, recents and transfer state are deliberately persistent in a different private preference store.

## Verification limits

The project builds and tests without emulator or device administration. Tests verify parser/repository contracts, legacy ID and edit retention, scope isolation and setting fallback, shared state transitions and confirmations, bounded series and capacity distinctions. Device input, TalkBack, complete visual matching and performance at extreme font scales require separate runtime validation. There is no actual host monitoring or service/storage operation, raw SMART inspection, filesystem history, multi-profile management or general-purpose terminal.
