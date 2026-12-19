# Nexora · offline Android dashboard

A native Jetpack Compose / Material 3 demo for an Arch Linux server. In a debug build, use **Demo accounts** on the sign-in screen to load the bundled offline administrator. The application ID is `io.nexora.mock`. See the [project handoff](../NEXORA_CONTEXT.md) for the current feature and verification status.

## Try it

- **Home:** tap a resource to change its time window (1m through 24h); tap/drag the graph or use Previous/Next to inspect timestamped readings. Network has separate download/upload traces and a NIC selector. Tap the storage donut to cycle through physical drives, use the adjacent picker for a specific drive, or choose **Open Storage** for the list.
- **Alerts:** tap a failed service to open the Failed filter and inspect unit details, logs and supported actions. Run the simulated backup from its alert or apply simulated updates; return Home to see the corresponding alerts change.
- **System:** choose Services, Storage, Processes, Network, Logs or Hardware. Storage lists physical drives; tap one for read/write I/O, health and device details. Filesystem readings are attributed to their parent drive, not shown as independent devices. Known used/available, unallocated and unmeasured capacity are distinguished. Process termination and service actions update the same runtime and journal.
- **Files:** use the bottom tab or the Home shortcut. Open the server root, jump to a quick folder, or revisit favorites and recent items. In a directory, use the toolbar to search, sort, show hidden items, or switch between list and grid. Long-press to select multiple entries; copy/cut, browse to a destination and paste. The **+** menu creates virtual folders, files or simulated uploads. File menus include move, rename, delete, download, favorites and properties/permissions. Preview sample images or edit text/configuration; Cancel or Back offers to discard unsaved changes. The transfer center shows active work, retries and history. Uploads can simulate an interruption for testing.
- **Apps / Terminal:** inspect and operate demo containers; the terminal accepts only a closed set of Kotlin demo verbs (`help` lists them). Inputs are never forwarded to any shell.
- **Top-right menu:** choose Mocha, Latte or System under **Appearance & settings**; edit profile labels, view backups/updates, open the original bundled snapshot, or confirm simulated power actions. The header’s profile selector still opens the server sheet.

## Data and safety

Demo Mode is the Android app's only mode. It uses a local profile, fixtures, and simulated operations. The future backend script will live alongside `android/` in the Nexora repository.

The activity-scoped ViewModel owns the shared host simulation and loads the persistent virtual filesystem for the stable profile ID. The host simulation has deterministic telemetry and advances every five foreground seconds. Host runtime mutations reset on process recreation. Profile labels, drive/NIC/range/theme preferences and virtual filesystem changes survive restarts. File operations are separate from the terminal’s fixed demo fixture. Transfer progress advances once per second while the activity is started, including on other tabs. It pauses in the background and resumes from the saved state, not from elapsed wall-clock time.

There is no internet or external storage permission, SSH, remote command execution, privileged operation or host filesystem access. SMART is a summary, not raw attributes or a self-test. Mount paths are not independent capacities. Android reads the bundled sample and app-private preferences; virtual paths never address the real filesystem. Uploads/downloads simulate records and progress, not device bytes. Image previews are original procedural illustrations; media, archives and binaries show sample metadata.

## Build and verification

Set `JAVA_HOME` to a compatible JDK and `ANDROID_HOME` to your Android SDK with platform 37 installed. From `android`, run:

```sh
./gradlew --console=plain :app:assembleDebug :app:testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk` and supports Android API 26 or later. The first build resolves dependencies. Use `--offline` after they are cached. JVM coverage includes legacy profile/display settings, seeded host operations, terminal grammar, chart gaps, time windows, drive accounting, route migration, filesystem integrity, profile persistence and transfer outcomes. Verify runtime visuals and accessibility on a device separately.

See [foundation and persistence](FOUNDATION.md), [host repository contract](app/src/main/java/io/nexora/mock/demo/API.md), [virtual filesystem contract](app/src/main/java/io/nexora/mock/files/data/API.md), and [Files integration](app/src/main/java/io/nexora/mock/files/ui/INTEGRATION.md).
