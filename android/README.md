# Nexora Android

A native Jetpack Compose and Material 3 dashboard for an Arch Linux server. Install the [Nexora Go service](../README.md#permanent-deployment), connect the phone to NetBird, then use **Connect Server** to scan the installer QR or enter its HTTPS address and fingerprint. A valid scan starts verification automatically. Sign in with the administrator created during server setup. The application ID is `io.nexora.mock`.

## Try it

- **Home:** tap a resource to change its time window (1m through 24h); tap/drag the graph or use Previous/Next to inspect timestamped readings. Network has separate download/upload traces and a NIC selector. Tap the storage donut to cycle through physical drives, use the adjacent picker for a specific drive, or choose **Open Storage** for the list.
- **Alerts:** tap a failed service to open the Failed filter and inspect unit details, logs and supported actions. Run the simulated backup from its alert or apply simulated updates; return Home to see the corresponding alerts change.
- **System:** choose Services, Storage, Processes, Network, Logs or Hardware. Storage lists drives, logical volumes and Linux MD arrays. Choose one for read/write I/O, health and device details. Known used/available, unallocated and unmeasured capacity are distinguished. Process termination and service actions update the same runtime and journal.
- **Files:** use the bottom tab or the Home shortcut. Open the server root, jump to a quick folder, or revisit favorites and recent items. In a directory, use the toolbar to search, sort, show hidden items, or switch between list and grid. Long-press to select multiple entries; copy/cut, browse to a destination and paste. The **+** menu creates virtual folders, files or simulated uploads. File menus include move, rename, delete, download, favorites and properties/permissions. Preview sample images or edit text/configuration; Cancel or Back offers to discard unsaved changes. The transfer center shows active work, retries and history. Uploads can simulate an interruption for testing.
- **Apps / Terminal:** inspect demo containers. Open Terminal to connect to the paired server’s OpenSSH service over NetBird after [authorizing the phone’s Ed25519 public key](../docs/ssh-setup.md).
- **Top-right menu:** choose Mocha, Latte or System under **Appearance & settings**; edit profile labels, view backups/updates, open the original bundled snapshot, or confirm simulated power actions. The header’s profile selector still opens the server sheet.

## Data and safety

The existing dashboard opens after the paired server validates the administrator. CPU utilization, topology, package temperature, clocks and load averages come from the server. RAM and swap use kernel byte counts and recorded server history. Home and Network share the selected server interface and its recorded rates. Storage uses read-only inventory, filesystem usage, MD membership, observed activity and per-device I/O. Storage actions are disabled. Monitoring times follow the phone time zone. Other telemetry and local operations remain previews. Missing measurements display **Unavailable**. A backend without the metrics APIs needs an upgrade. Existing preview profiles remain readable. **Settings → Account & server connection** shows verified identity, trust status, and the current session. If verification fails, Nexora locks protected screens and offers Retry, Change Server, and Forget Server. Administration shows the signed-in administrator. Account management happens on Arch.

The activity-scoped ViewModel owns the shared host simulation and loads the persistent virtual filesystem for the stable profile ID. The host simulation has deterministic telemetry and advances every five foreground seconds. Host runtime mutations reset on process recreation. Profile labels, drive/NIC/range/theme preferences and virtual filesystem changes survive restarts. File operations are separate from the terminal’s fixed demo fixture. Transfer progress advances once per second while the activity is started, including on other tabs. It pauses in the background and resumes from the saved state, not from elapsed wall-clock time.

The app uses network access for paired HTTPS and SSH over NetBird and requests camera permission when the scanner opens. Manual pairing works without the camera. Android Keystore protects the saved configuration, any remembered session token and the encrypted device SSH key. SSH uses its own trusted host fingerprint. Files uses SFTP after Android screen-lock confirmation. [Files setup](../docs/file-management.md#native-sftp-on-android) · [API contract](../docs/backend-api.md) · [Project handoff](../NEXORA_CONTEXT.md)

## Build and verification

Set `JAVA_HOME` to a compatible JDK and `ANDROID_HOME` to your Android SDK with platform 37 installed. From `android`, run:

```sh
./gradlew --console=plain :app:assembleDebug :app:testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk` and supports Android API 26 or later. The first build resolves dependencies. Use `--offline` after they are cached. JVM coverage includes legacy profile/display settings, seeded host operations, terminal grammar, chart gaps, time windows, drive accounting, route migration, filesystem integrity, profile persistence and transfer outcomes. Verify runtime visuals and accessibility on a device separately.

See [foundation and persistence](FOUNDATION.md), [host repository contract](app/src/main/java/io/nexora/mock/demo/API.md), [virtual filesystem contract](app/src/main/java/io/nexora/mock/files/data/API.md), and [Files integration](app/src/main/java/io/nexora/mock/files/ui/INTEGRATION.md).
