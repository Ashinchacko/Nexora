# Offline Files repository API

Package `io.nexora.mock.files.data` is independent of existing telemetry/services. Only `PreferencesFilesStore` uses Android, strictly for app-private preferences. Virtual paths never reach filesystem, shell, network, permissions, picker, or external-storage APIs. Downloads never export bytes; uploads never read device bytes. Image/archive/media previews are sample metadata; uploaded text has an explicit placeholder, not imported content.

## Lifecycle and construction

Create one `PersistentFilesRepository(stableProfileId, PreferencesFilesStore(applicationContext))` per selected profile in its ViewModel. `MemoryFilesStore` is an injected test/demo store. Observe `state: StateFlow<FilesState>` with Compose lifecycle collection. All repository mutations are synchronized and return `FileResult(success, message)` rather than throwing for invalid user inputs. State publishes only after successful persistence; store errors leave it unchanged. Constructing on a bad, oversized, incompatible, or structurally corrupt record safely loads the complete seed. Next successful mutation replaces the bad record. Profile IDs remain separate preference keys. No global ticker: lifecycle-owned UI coroutine may call `advance(1)` every second while STARTED; active transfers are persisted and resume from their last simulated progress after process restart.

## State / browsing

`FilesState.entries: List<VirtualFile>` includes root and every ancestor. Start browsing at `/home/alex`; `children(path)` returns immediate children and `entry(path)` looks up a canonical virtual path. Sort/filter/search are UI projections. `VirtualFile` has `path`, derived `name`/`parentPath`, `directory`, typed `kind`, `sizeBytes`, `modifiedAt` (epoch milliseconds), `owner`, `group`, `mode` (three octal digits), derived `symbolicMode`, nullable `text`, `editable`, and bounded `metadata`. Directories have zero own size; aggregate recursively in UI if needed. `FileKind` covers Folder, Text, Config, Script, Log, Image, Archive, Media, Binary. No commands execute, regardless of permissions or script contents.

Favorites are virtual paths; recents are 30 most recently opened distinct paths. Renames/moves remap both; deletes remove them. Copy preserves metadata and content but does not favorite/open the new copies.

`VirtualPaths.canonical` requires absolute virtual paths, normalizes repeated separators / `.` / `..`, rejects traversal above virtual root, NUL/control characters/backslashes, and caps path/component lengths. `VirtualPaths.child` requires a single safe name; user-entered names cannot contain separators or be `.`/`..`. These helpers throw on invalid inputs; repository mutation wrappers turn errors into `FileResult`.

## Mutations

- `createFolder(parent,name)`, `createFile(parent,name,text="")`; extension determines file kind. Binary/image/etc sample creation accepts no text.
- `rename(path,name)`, `copy(paths,destination)`, `move(paths,destination)`, `delete(paths)`. Copy/move/delete are whole-batch atomic and recursively include descendants. Selecting a folder and its child is deduplicated. Missing sources, duplicate target names, collisions and moving/copying into a descendant reject the entire batch. There is no implicit overwrite. Root is protected. UI cut clipboard should store selected virtual paths and call `move` on Paste; clear clipboard only on success.
- `toggleFavorite(path)`, `open(path)` (updates recents).
- `updateMetadata(path,owner,group,mode)` accepts octal `755` / `0755` or symbolic `rwxr-xr-x` / `drwxr-xr-x`. Only basic rwx bits; no setuid or special modes. Owners/groups are validated labels; permissions are metadata, not authorization enforcement.
- `saveText(path,text)` only accepts editable Text/Config/Script/Log kinds, at most 32,768 characters without NUL. UTF-8 byte size updates on save.

## Transfers

`enqueueUpload(destination,name,sizeBytes,failAtPercent=null)` queues sample metadata at an existing virtual folder. Size is 0–10 GiB. For an interactive failure demo pass e.g. `50`; no network involved. `enqueueDownload(paths)` queues a metadata-only download including recursive total bytes. No Android picker and no export target.

`FileTransfer`: string `id`, `name`, `direction: Upload|Download`, `destination`, `sizeBytes`, `transferredBytes`, `status: Queued|Running|Completed|Failed|Cancelled`, `speedBytesPerSecond`, optional `failAtPercent` / `error`, `sourcePaths`; derived `progress` (0–1) and `remainingSeconds` (null when not advancing).

`advance(seconds=1)` accepts 1–86,400; all active jobs advance deterministically at 512 KiB/s, including zero-byte completion. Upload only creates its virtual file atomically upon completion, after rechecking folder, collision and entry cap. A folder removed/moved or competing name created while queued causes Failed without overwriting anything. Download verifies source existence at completion. Failure leaves error/history; `retryTransfer(id)` accepts Failed/Cancelled, resets progress and clears the injected failure for a successful retry when destination/source remains valid. `cancelTransfer(id)` accepts active jobs only. Completed jobs cannot retry. Cancellation never creates a file.

Limits: 1,000 entries; 60 newest transfer records; 10 active jobs; 30 recents; 1,500,000 serialized characters; text and metadata bounded independently. Operations that exceed a cap fail atomically. Persisted records use validated version-1 JSON, including transfer clock, IDs/progress/history. No payload bytes are persisted for binary samples.

## Verification

`JAVA_HOME=/home/strangeship/.local/opt/android-studio/jbr ANDROID_HOME=/home/strangeship/Android/Sdk ./gradlew --offline :app:testDebugUnitTest --tests 'io.nexora.mock.files.data.FilesRepositoryTest'`

Tests cover seed ancestry/type metadata, canonical paths, root/collision/cycle and batch atomicity, subtree metadata/bookmark remapping, text/permissions, per-profile restart round trips, malformed records/private store errors, deterministic transfer failure/retry/cancel/success, destination changes, persisted running progress, bounded history and active limits.
