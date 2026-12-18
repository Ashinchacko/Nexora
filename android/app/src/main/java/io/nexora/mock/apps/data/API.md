# Apps data contract (offline Arch demonstration)

`PersistentAppsRepository(profileId, AppsStore, volumes, reservedPorts)` owns one profile's versioned snapshot. Use `PreferencesAppsStore(context)` in the app; `MemoryAppsStore` in JVM tests. `state: StateFlow<AppsState>` includes managed apps, shortcuts, resource inventory, jobs, logs, pin flags and stable combined tile order. IDs are stable and profile-scoped. Saves precede publication; malformed state fails closed without overwriting it. Owners refresh before writes under a process-wide lock.

## Integration

Create repositories in the activity ViewModel, not in composables. Call `advance(1)` from the existing shared foreground clock even when Apps is not selected. Progress is deterministic and persisted; recreation resumes at the saved stage. Background wall time is intentionally not counted. Inject `volumes = { AppsAdapters.volumes(raid.state.value) }` so current RAID mount eligibility remains authoritative. The seed volume identity is `array-data`. Only absolute canonical virtual subfolders of an available mounted volume are accepted; app storage cannot overlap another managed app. Paths are never opened on Android or a server.

`AppsCatalog.entries` contains 29 reference entries with branding, descriptions, categories and official links. Filter with `AppsCatalog.categories`; `installable` is true **only** for the explicitly versioned Immich and Syncthing simulation fixtures. These are not claims of Arch/Podman production compatibility. Seeded Jellyfin, Nextcloud and Vaultwarden are illustrative installed snapshots, not install templates.

`install(InstallRequest(catalogId, mode, volumeId, storagePath, port, version, name))` validates before enqueueing. `version` must equal `CatalogApp.templateVersion`, never `latest`. Immich's `demo-immich-v1` fixture labels its upstream-era v1.132.3 layout and models server, machine learning, Redis and database services. It is not a recommendation for the current release. Real operators must consult release-matched upstream compose files and migration guidance. Syncthing `demo-syncthing-v1` supports Podman or native mode; native mode creates no Podman resources. GUI endpoint ports are modeled, not all protocol ports or real listeners. Inject existing service ports with `reservedPorts`; defaults reserve 22/80/443. Ports remain reserved for stopped managed apps.

Stages: Validating → PreparingStorage → PullingImages (Podman) / PreparingNativeService (native) → CreatingResources → Starting → HealthCheck → Completed, over 30 simulated seconds. `cancelJob` and `retryJob` preserve history. Storage loss fails pending jobs and running health; remount and explicitly retry/restart. No background service, executor, backend or worker is created here.

## Management and safety

`appAction(id, ResourceAction)` supports Start/Stop/Restart and container-only Pause/Resume. Remove requires exact `REMOVE <display name>` and removes simulated resources/data references, not actual bytes. Active installation must first finish/cancel. `resourceAction` accepts lifecycle operations only on containers/pods and checks current state/dependencies. Removal always requires exact `REMOVE <resource name>`, rejects dependents and rejects active containers/pods. Thus images, networks and volumes cannot be deleted while referenced. No force-remove bypass exists.

`saveShortcut(name,url,id?)`, `togglePin`, `reorder(allIds)`, and `removeShortcut(id,confirmation)` persist changes. Shortcuts accept http(s), prohibit embedded URL credentials and never fetch URLs. Only the UI's explicit user-configured-link Open action should launch a browser; official metadata must not be fetched by catalog rendering. URLs are not connectivity/health checks. Environment values are mask-only placeholders; no credentials, scripts or executable commands are accepted or persisted.

## Marketplace and local imports

`AppsStoreActions` retains one-tap catalog installs and shared 20-foreground-second updates. Update jobs retain the installed version until completion, are duplicate guarded, persist progress/history and support failure/retry/cancel. Resource identities and virtual app data remain intact on update. Removal deletes only Apps references and never mutates virtual Files content. New profiles start unpinned; explicit toggles persist. Legacy saved pins are retained because old seeded and user-selected pins cannot be distinguished.

`validateLocalAppMetadata(fileName, sizeBytes, mimeType?, manifestBytes?)` returns typed metadata or null. It accepts APK and native Arch `.pkg.tar[.zst/.xz/.gz]` display metadata only; this is classification, not package authenticity verification. No package is opened, extracted, installed or executed. Arbitrary ZIPs/source archives are rejected. A bounded `.json` deployment manifest must parse as a known Nexora versioned template and is routed through existing guarded `InstallRequest` validation. `importLocalApp(metadata,name,iconKey)` revalidates metadata; duplicate APK/Arch entries are rejected. Android and native imports never create Podman resources. The old name-only `addLocalApp` rejects calls without selected validated metadata.

Optional local metadata is persisted compatibly in schema v2; v1 and previous v2 payloads remain readable. Icons accept bundled catalog keys or strict `local-icon:<profile sha256>/<UUID>.png` private identifiers; no external URI/path is accepted. The renderer must enforce active-profile ownership before resolving private icons.

## Read-only adapters

- `AppsAdapters.health(state)` projects shared app health.
- `containers(state)` and `services(state)` project existing demo model types with stable app-prefixed IDs. Merge rather than replace unrelated inventory. Native app services have no executable unit contents.
- `volumes(raidState)` returns trusted `FileVolume` mount descriptions.
- `storageDependencies(state)` returns application-to-volume RAID dependency nodes for preview integration; don't overwrite RAID's persisted authority with these projections.

All CPU/memory/image-size samples and logs are synthetic. No research, package installation, network connection, real filesystem mutation, process operation or backend request occurs in this package.

## Verification

From `android`:

```sh
JAVA_HOME="$HOME/.local/opt/android-studio/jbr" ANDROID_HOME="$HOME/Android/Sdk" ./gradlew --offline --console=plain :app:testDebugUnitTest --tests 'io.nexora.mock.apps.data.*'
```

Focused tests cover catalog/template gating, per-profile persistence, invalid URLs and paths, port conflicts, job recreation/cancel/retry, storage loss, native/container differences, dependency checks, destructive confirmations, stale owners, malformed snapshots and save failures.
