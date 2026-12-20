# Apps shell integration

`LiveAppsScreen` opens in the verified paired dashboard with the Installed, Discover, Updates and Podman tabs. It uses the existing monochrome components, saved tab and list state, and motion transitions. Discover displays a placeholder for the future catalog.

Installed is a local launcher. `LauncherRegistry` stores versioned entries in the app-private `apps_launcher_v1` preferences under a hash of the pairing fingerprint and address. Entries hold a name, HTTP(S) URL, description, icon and optional container or systemd service links keyed by runtime context and resource ID. Existing preview entries do not identify a paired server and are excluded. Registration, editing and removal affect the launcher only. Open and Test hand validated links to Android's external browser.

The launcher offers the bundled Nexora category glyphs, a generic icon and Android's image picker. The explicit favicon action requests the configured HTTPS origin's `/favicon.ico` with platform certificate validation, no redirects, bounded reads and the existing private raster normalization. PNG frames from ICO files are supported. Unsupported images fall back to the current icon. Icon data stays in the app's server-specific directory.

Pods, images, volumes, networks, containers and services come through the existing verified administrator HTTPS session. The activity ViewModel keeps bounded per-session inventory and update snapshots, shares overlapping reads and clears them on session replacement. Active container detail screens poll the scoped stats endpoint. Logs are fetched on demand and kept only in the viewer. Lifecycle actions use explicit confirmation. The server checks authorization and verifies the requested state.

Updates reads cached checks and jobs from the server. Registry lookups begin only on Check for updates. An individual container can request a scoped check. Android requires a successful full-runtime result for the up-to-date summary. The launcher marks associated multi-workload entries for manual coordination. Server-side eligibility and per-owner authorization remain authoritative. The foreground notification observer uses the existing inbox and notification delivery deduplication. It reads inventories and cached job status without initiating registry checks.

The legacy `apps/data`, catalog, category and preview screens continue to support older fixtures and compatibility tests. They do not provide inventory, installations or actions to the paired Apps tab.
