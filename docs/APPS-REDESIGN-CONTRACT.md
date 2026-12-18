# Nexora Apps Redesign — historical v1 contract

> **Historical contract.** Apps Showcase added typed simulated local imports, private user-selected images and the compact storefront. The later Podman redesign opens a flat container list, replaces its action menu and removes Home pins. See [NEXORA_CONTEXT.md](../NEXORA_CONTEXT.md) and current source for the latest contracts.

## Current additive integration contract

- `InstalledScreen`: trailing `onDetails` routes card bodies to details; `onOpen` launches.
- `DiscoverScreen`, `CategoryScreen`, `ApplicationListItem`: trailing `onLaunch` separates Open from body details.
- `UpdatesScreen`: trailing `recentlyUpdated: List<StoreApp>` is supplied only from completed update-job history.
- `AddWebAppScreen`: `onSave(name,url,iconKey)` plus trailing `onPickIcon` / `selectedIconKey` for device images.
- `AddLocalAppScreen`: trailing `pickedType`, `validationError`, `onPickIcon`, `selectedIconKey`; Add is gated by validated picker metadata. Integration calls `importLocalApp(metadata,name,iconKey)`, never the obsolete name-only entry point.
- Home and Apps omit pin controls. Legacy saved pin fields remain decodable.
- `LocalAppIconProfileHash` scopes app-private raster rendering. Icons are chosen from bundled artwork or a bounded device picker. Favicon networking is **not implemented**.
- `onWishlist` is retained only for source compatibility; no wishlist action is displayed.
- Preserve five bottom destinations, four fixed Apps tabs, one Demo Mode indicator, offline resources and guarded simulator operations. Podman opens Containers and exposes Pods, Images, Volumes and Networks through Resources.

## Historical original contract (not a current freeze)

All agents MUST build against these exact names/signatures. Do not rename, do not change
parameter order. If something is genuinely impossible, report it; do not silently diverge.

Project root: `/home/strangeship/Home Server`
Android module: `android/` (namespace `io.nexora.mock`, package root `io.nexora.mock`)
Build EVERY time with: `cd "/home/strangeship/Home Server" && ./tools/nexora-build.sh :app:compileDebugKotlin`
(that wrapper serializes Gradle with flock — never call `./gradlew` directly, never run parallel builds.)

## Hard rules
- Do not touch `apps/management/ManagementRules.kt` logic, `PodmanPane.kt` internals, or any non-Apps feature
  (Home, System, Files, Terminal, RAID, Storage). Podman keeps all advanced capability.
- No network calls, no INTERNET permission, no real installs. Demo Mode only.
- No screenshots / preview images / promotional banners anywhere.
- Persist state only through `AppsCodec` (schema `v` bumped to 2, still decode v1).
- Never invent ratings, download counts, or popularity stats.
- Every new Compose file goes in package `io.nexora.mock.apps.store` under
  `android/app/src/main/java/io/nexora/mock/apps/store/`.

---

## 1. Enums & types (owner: data-core, file `apps/data/AppsModels.kt`)

```kotlin
enum class AppCategory(val label: String) {
    PhotosMedia("Photos & Media"), FileSyncCloud("File Sync & Cloud"), Productivity("Productivity"),
    SmartHome("Smart Home"), Security("Security"), Monitoring("Monitoring"),
    DeveloperTools("Developer Tools"), Utilities("Utilities");
    companion object { fun fromLabel(v: String): AppCategory? }
}

enum class AppKind { ServerApp, AndroidApp, WebShortcut, Podman }

/** Marketplace lifecycle. Drives every Install/Open/Update button in the UI. */
enum class StoreState { Available, Preparing, Downloading, Installing, FinishingSetup, Installed, UpdateAvailable, Updating, Failed }

/** Ordered stages shown by InstallationProgress. */
enum class StoreStage { Preparing, Downloading, Installing, FinishingSetup, Installed;
    companion object { val activeOrder = listOf(Preparing, Downloading, Installing, FinishingSetup) }
}

enum class ManageAction { Open, Info, ToggleHome, Update, Restart, Remove }
```

### Catalog entry (owner: data-core, file `apps/data/AppsCatalog.kt`)
```kotlin
data class CatalogApp(
    val id: String,                 // stable slug, e.g. "immich"
    val name: String,
    val summary: String,            // one line, <= ~52 chars, list row
    val description: String,        // 1-2 sentences for detail screen
    val category: AppCategory,
    val website: String,            // https project site
    val license: String,            // e.g. "AGPL-3.0", "MIT", "GPL-3.0"
    val iconKey: String,            // asset key, see §6
    val kind: AppKind = AppKind.ServerApp,
    // legacy/advanced fields kept for Podman templates; may be empty for plain catalog rows
    val modes: Set<AppMode> = emptySet(),
    val templateVersion: String? = null,
    val defaultPort: Int? = null,
    val services: List<String> = emptyList(),
    val releaseNote: String = ""
)
```
`object AppsCatalog` must expose:
```kotlin
val entries: List<CatalogApp>            // exactly the 29 apps in §5
val byCategory: Map<AppCategory, List<CatalogApp>>
fun find(id: String): CatalogApp?
fun categories(): List<AppCategory>       // the 8, in the order listed above
const val SCHEMA_VERSION = 2
```

### UI projection — the ONLY type UI screens consume
```kotlin
data class StoreApp(
    val catalogId: String, val name: String, val summary: String, val description: String,
    val category: AppCategory, val iconKey: String, val website: String, val license: String,
    val kind: AppKind, val state: StoreState, val progress: Int,      // 0..100
    val stage: StoreStage?, val version: String?, val availableVersion: String?,
    val onHome: Boolean, val installedId: String?, val removable: Boolean
)
/** Pure mapping. UI never reads ManagedApp/AppsState directly. */
object StoreProjection {
    fun list(state: AppsState): List<StoreApp>        // installed first, then available catalog, all 29
    fun one(state: AppsState, catalogId: String): StoreApp?
    fun installed(state: AppsState): List<StoreApp>
    fun updates(state: AppsState): List<StoreApp>
    fun byCategory(state: AppsState, c: AppCategory): List<StoreApp>
    fun search(state: AppsState, query: String): List<StoreApp>   // name, summary, description, category label
}
```

### Facade used by UI (owner: data-core)
```kotlin
interface AppsStoreActions {
    fun install(catalogId: String): AppsResult        // one-tap; no config args at all
    fun cancel(catalogId: String): AppsResult
    fun update(catalogId: String): AppsResult
    fun updateAll(): AppsResult
    fun remove(catalogId: String): AppsResult         // simulated uninstall; never touches real server
    fun toggleHome(catalogId: String): AppsResult
    fun restart(catalogId: String): AppsResult
    fun saveWebApp(name: String, url: String, iconKey: String?, onHome: Boolean): AppsResult
    fun addLocalApp(name: String, iconKey: String?): AppsResult
}
```
`PersistentAppsRepository` implements `AppsStoreActions`. Existing `AppsRepository` methods stay.
`AppsResult(success, message, id)` unchanged.

### Repository behaviour required (owner: data-core)
- `install(catalogId)` → creates an install job in `Preparing`, state `Preparing`, progress 0.
  Idempotent: a second call while active returns `success=false, "Already installing"`.
  One active job per catalogId, ever.
- `advance(seconds)` advances jobs: Preparing 0-15%, Downloading 15-55%, Installing 55-90%,
  FinishingSetup 90-99%, then `Installed` (100). Total ≈ 20 foreground seconds.
  Progress is smooth (no big jumps). On finish: app becomes installed, `StoreState.Installed`.
- `remove` sets `Failed`-safe removal: drops app + resources + job, returns to `Available`.
- `update(catalogId)` → `Updating` with progress, then `Installed` and clears `availableVersion`.
- Persisted across restarts via codec (schema v2, v1 still decodes).
- Seed: Immich, Syncthing, Jellyfin, Nextcloud, Vaultwarden installed at `Installed`;
  Immich + Syncthing have `availableVersion` set (so Updates is non-empty); PhotoPrism/Navidrome/
  Audiobookshelf/Gitea/HomeAssistant/UptimeKuma `Available`.

---

## 2. Icon component (owner: ui-kit, file `apps/store/AppIcon.kt`)

```kotlin
@Composable fun ApplicationIcon(iconKey: String?, name: String, size: Dp = 48.dp, modifier: Modifier = Modifier)
/** Material fallback by category; NEVER a bare first letter. */
@Composable fun categoryIconFor(category: AppCategory): ImageVector
fun knownIconKeys(): Set<String>   // must match §6 exactly
```
Icon rendering: rounded (12.dp) container with subtle surface tint, vector drawable from `R.drawable`.
`ApplicationIcon` resolves `iconKey` → `R.drawable.<key>`; if missing, falls back to `categoryIconFor`.

## 3. Shared components (owner: ui-kit, file `apps/store/ApplicationComponents.kt`)
```kotlin
@Composable fun ApplicationListItem(app: StoreApp, onOpen: () -> Unit, onInstall: () -> Unit,
                                    onOpenMenu: () -> Unit, modifier: Modifier = Modifier)
@Composable fun CategoryListItem(category: AppCategory, onClick: () -> Unit, modifier: Modifier = Modifier)
@Composable fun ApplicationIdentityHeader(app: StoreApp, modifier: Modifier = Modifier)
@Composable fun ApplicationInformationCard(app: StoreApp, onOpenWebsite: () -> Unit, modifier: Modifier = Modifier)
@Composable fun InstallButton(state: StoreState, progress: Int, onClick: () -> Unit, modifier: Modifier = Modifier)
@Composable fun ApplicationStatusIndicator(state: StoreState, modifier: Modifier = Modifier)
@Composable fun AppSearchBar(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier)
@Composable fun AppEmptyState(title: String, message: String, icon: String?, modifier: Modifier = Modifier)
@Composable fun SectionHeading(text: String, action: String? = null, onAction: (() -> Unit)? = null)
```

## 4. Screens — exact signatures (each is its own file in `apps/store/`)

```kotlin
// DiscoverScreen.kt
@Composable fun DiscoverScreen(apps: List<StoreApp>, query: String, onQueryChange: (String) -> Unit,
    onCategory: (AppCategory) -> Unit, onAllApps: () -> Unit,
    onOpen: (String) -> Unit, onInstall: (String) -> Unit, modifier: Modifier = Modifier)

// CategoryScreen.kt  (back arrow beside category title)
@Composable fun CategoryScreen(category: AppCategory, apps: List<StoreApp>, onBack: () -> Unit,
    onOpen: (String) -> Unit, onInstall: (String) -> Unit, modifier: Modifier = Modifier)

// AppDetailScreen.kt
@Composable fun AppDetailScreen(app: StoreApp, onBack: () -> Unit, onInstall: () -> Unit,
    onOpen: () -> Unit, onManage: () -> Unit, onWishlist: () -> Unit,
    onOpenWebsite: () -> Unit, modifier: Modifier = Modifier)

// InstalledScreen.kt
@Composable fun InstalledScreen(apps: List<StoreApp>, onOpen: (String) -> Unit,
    onManage: (String) -> Unit, onAdd: () -> Unit, modifier: Modifier = Modifier)

// UpdatesScreen.kt
@Composable fun UpdatesScreen(apps: List<StoreApp>, onUpdate: (String) -> Unit,
    onUpdateAll: () -> Unit, modifier: Modifier = Modifier)

// InstallationScreen.kt
@Composable fun InstallationScreen(app: StoreApp, onBack: () -> Unit, onCancel: () -> Unit,
                                   modifier: Modifier = Modifier)

// InstallationProgress.kt
@Composable fun InstallationProgress(state: StoreState, progress: Int, stage: StoreStage?,
                                     modifier: Modifier = Modifier)
@Composable fun InstallationStageItem(stage: StoreStage, reached: Boolean, active: Boolean,
                                      modifier: Modifier = Modifier)

// AppManagementSheet.kt
@Composable fun AppManagementSheet(app: StoreApp, onDismiss: () -> Unit,
    onAction: (ManageAction) -> Unit, modifier: Modifier = Modifier)
@Composable fun AppRemovalDialog(app: StoreApp, onDismiss: () -> Unit, onConfirm: () -> Unit)

// AddAppSheet.kt
enum class AddAppChoice { WebApp, LocalApp, Browse }
@Composable fun AddAppSheet(onDismiss: () -> Unit, onChoose: (AddAppChoice) -> Unit)

// AddWebAppScreen.kt
@Composable fun AddWebAppScreen(onBack: () -> Unit,
    onSave: (name: String, url: String, iconKey: String?, onHome: Boolean) -> Unit,
    modifier: Modifier = Modifier)

// AddLocalAppScreen.kt
@Composable fun AddLocalAppScreen(onBack: () -> Unit, onPickFile: () -> Unit,
    pickedName: String?, onAdd: (name: String, iconKey: String?) -> Unit,
    modifier: Modifier = Modifier)

// PodmanScreen.kt — thin, keeps ALL existing capability
@Composable fun PodmanScreen(repository: io.nexora.mock.apps.data.AppsRepository, modifier: Modifier = Modifier)
```

## 5. Catalog content — exactly these 29, these categories, in this order
Photos & Media: immich, jellyfin, photoprism, navidrome, audiobookshelf
File Sync & Cloud: syncthing, nextcloud, filebrowser, seafile
Productivity: paperless, vikunja, bookstack, joplinserver
Smart Home: homeassistant, nodered, mosquitto
Security: vaultwarden, adguard, pihole
Monitoring: uptimekuma, grafana, netdata
Developer Tools: gitea, forgejo, codeserver
Utilities: homepage, homebox, stirlingpdf, freshrss

Licenses (use these): immich AGPL-3.0 · jellyfin GPL-2.0 · photoprism AGPL-3.0 · navidrome GPL-3.0 ·
audiobookshelf GPL-3.0 · syncthing MPL-2.0 · nextcloud AGPL-3.0 · filebrowser Apache-2.0 · seafile AGPL-3.0 ·
paperless-ngx GPL-3.0 · vikunja AGPL-3.0 · bookstack MIT · joplinserver AGPL-3.0 · homeassistant Apache-2.0 ·
nodered Apache-2.0 · mosquitto EPL-2.0 · vaultwarden AGPL-3.0 · adguard GPL-3.0 · pihole GPL-2.0 ·
uptimekuma MIT · grafana AGPL-3.0 · netdata GPL-3.0 · gitea MIT · forgejo GPL-3.0 · codeserver MIT ·
homepage GPL-3.0 · homebox MIT · stirlingpdf MIT · freshrss AGPL-3.0

## 6. iconKey ↔ drawable (assets must match EXACTLY)
immich, jellyfin, photoprism, navidrome, audiobookshelf, syncthing, nextcloud, filebrowser,
seafile, paperless, vikunja, bookstack, joplinserver, homeassistant, nodered, mosquitto,
vaultwarden, adguard, pihole, uptimekuma, grafana, netdata, gitea, forgejo, codeserver,
homepage, homebox, stirlingpdf, freshrss
Each → `android/app/src/main/res/drawable/ic_app_<iconKey>.xml` (vector XML, 24dp viewport,
`android:width/height="24dp"`, solid fills, NO external refs, brand-ish colors).
`knownIconKeys()` returns the 29 keys above.

## 7. Visual constants (all agents)
Background #181824 · Surface #222230 · Elevated #2D2D3D · Primary #CBA6F7 · Text #E6E3F0 ·
Secondary text #A6A6BA · Success #A6E3A1 · Warning #F9E2AF · Error #F38BA8
16.dp horizontal padding · 12–16.dp section spacing · 12–16.dp card radius · ≥48.dp touch targets ·
compact type · no heavy elevation · no oversized headings · subtle animate*AsState on state change.
Use `MaterialTheme.colorScheme` where it already matches; a local `StoreColors` object in
`AppIcon.kt` (`internal`) may hold the exact hexes.

## 8. Navigation integration (owner: integrate, `NexoraApp.kt` only)
Apps root = tabs `Installed | Discover | Updates | Podman` with a purple underline
(`PrimaryTabRow` is fine), NOT scrollable. Internal Apps route state:
```kotlin
sealed route: Tab(Int), Category(AppCategory), Detail(String catalogId), Installing(String catalogId),
               AddWeb, AddLocal
```
Back handling: Detail/Category/Installing/Add* → previous; from tab root → main BackHandler.
Header stays the existing Nexora header on tab screens; detail/category/install use compact
back app bar (`onBack` param already in signatures). Bottom nav unchanged.
Success snackbar/message on install completion; keep ONE Demo Mode indicator (already in header).
