# Live Files

## Native Files over NetBird

Files uses the paired Linux account for Root, Home and all mounted locations. Android verifies its administrator session, device screen lock, VPN route and pinned SSH host key before opening the existing SFTP subsystem. The Go service supplies optional storage labels, capacity and RAID information. It remains unprivileged and is outside the new file operation path.

Root opens the real `/`; Home uses the authenticated SFTP home. A live mount catalog identifies additional local filesystems and subvolumes. Opening a path from a storage card, Root, a breadcrumb or an absolute bookmark resolves to the same underlying directory. Browse Linux-readable system directories normally. Ordinary actions use the paired UID. For eligible operations that require root, Files reviews the requested paths and opens its interactive sudo dialog. Sensitive system, boot, credential, application and snapshot paths are protected.

The Files home lists storage and saved locations. Inside a directory, the eye button shows or hides ordinary dotfiles. The compact toolbar also provides breadcrumbs, search, sorting, list/grid and file actions. Mount diagnostics are in Properties. Long-press starts selection. Search defaults to the current listing and can explicitly scan a bounded subtree without following links or crossing mounts. The browser caches listings under the verified pairing and shows refresh failures separately. Counts come from successful listings, with hidden and protected names filtered according to the view.

## Enable native changes

From a trusted complete checkout, sign in as the paired Linux account and run the standalone helper installer with your interactive administrator credentials.

```sh
sudo bash deploy/files-sftp/install.sh "$(id -un)"
```

The installer provisions a root-owned fixed command and offers per-user lingering for background jobs. The command itself runs as the same ordinary Linux UID as SFTP and rejects root. Nexora opens a sibling exec channel in the pinned SSH session, sends bounded structured requests on stdin and never constructs commands from paths. The helper enables real access diagnostics, file and folder creation, rename, copy and move, permanent deletion, mode and permitted group changes, and guarded upload and text writes. No SSH daemon, firewall, HTTPS service, sudo policy or existing storage ownership changes are required. Existing SFTP browsing remains available before installing the helper.

The separate **administrator Files** enrollment is optional. It installs a root-owned command for the selected Linux account and does not change sudo policy. Each elevated request goes through the existing pinned SSH sudo challenge. The password is used only in memory. The helper accepts an operation and validated arguments, records the reviewed request in root-owned storage, and starts a systemd worker. The owner can query its read-only receipt without elevation. Accepted jobs continue after SSH disconnect and report an interruption after reboot. Android checks the saved operation ID instead of replaying the request.

Storage mount roots, sensitive service and security paths, active known data locations, symlinks, hardlinks, and unexpected or read-only mounts are excluded from elevated mutations. The systemd worker and the Go service have separate privileges. The Go service does not submit administrative Files work.

Use **Delete permanently** from the item menu. If the folder requires administrator access, eligible files and directories open the sudo review directly. If Linux denies ordinary deletion during preflight, a single eligible item can be reviewed separately with sudo. An accepted deletion refreshes the folder when the server reports its result. Transfers retains the job status. A confirmed sudo password rejection is shown in Files. An uncertain SSH result is reconciled by the original job ID.

The helper verifies expected live mount IDs, checks configured missing mounts and uses descriptor-relative operations. Kernels authorize ACL, sticky-directory and effective permissions. Rename and new data publication use no-replace semantics. An explicitly approved Replace is limited to eligible files. Directory conflicts offer Keep both, Skip or Cancel. Cross-filesystem moves stage and verify the copy before attempting to remove the source. The helper may leave completed copies or quarantined data if a source changes or disappears during the operation. Inspect both folders before retrying a partial result.

## Transfers and recovery

Install the matching helper before using the new transfer controls. Persistent copy, move, delete, folder size, recursive permissions and ZIP jobs run under the paired account’s systemd user manager. Enable lingering to keep it available after logout. The helper permits three concurrent jobs and shows 16 recent entries. Open **Transfers** after reconnecting to check a submitted request before repeating an operation. The phone records a request ID before dispatch so that an interrupted response can be reconciled without resubmitting the change. Recursive changes can partially complete if individual entries change or permissions are denied.

Select files or a folder with Android’s document picker. Folder uploads create a new directory, retain empty folders, and queue each file for verified resume. Folder selection is limited to 200 items, 50 files, and 16 levels. Setup can leave empty directories if interrupted before queuing. A foreground service transfers data over verified SSH while the browser is closed. Transfers can pause, retry or resume from verified checkpoints. After an interruption, unlock Files and check **Transfers**. If a provider revokes access, select the document again. A restart discards progress. Check available phone space for private download staging and server space for uploads and ZIP archives. If publication to a document provider is interrupted, inspect the destination before trying again.

Reads and previews use SFTP. Uploads use a size-bounded stream to the fixed helper because raw SFTP write modes cannot guarantee no-clobber publication on a still-mounted filesystem. The helper stages a private file until completion. Text saves compare the SHA-256 digest of the original downloaded text, preserve compatible metadata, and verify changes before replacing the file. Directory exports create a bounded ZIP on the server and download it through SFTP. ZIP extraction stages a new directory, rejects unsafe paths, links, encrypted entries and oversized trees, and publishes the directory only after verification. Android uses the system document picker and private staging for downloads. A provider that refuses cleanup may retain an incomplete local document after a write error.

## Diagnose a folder

Open its **Properties → Permissions** for the effective SSH account, owner, group, mode, mount status and ACL where available. Linux can allow a directory listing while denying creation, rename or delete in the same directory. A writable filesystem flag does not establish directory permissions.

Compare from Nexora Terminal under the paired account. Paste the actual path from Files between the quotes and repeat for each mount or folder.

```sh
target='/actual/mounted/data/path'
id
findmnt --target "$target" --output TARGET,SOURCE,FSTYPE,VFS-OPTIONS
namei -l -- "$target"
stat --format='%U %G %a %n' -- "$target"
ls -ld -- "$target"
getfacl -p -- "$target"
test -w "$target" && test -x "$target" && printf 'Account can write and traverse this directory\n'
```

If a mount is absent, restore the expected mount before making changes. If it is read-only, review its status locally. For supported writable data mounts, **Configure access** in Properties reviews and authorizes a named-user ACL directly on the verified mount root. This means the selected UID can create, rename and remove authorized entries there. The helper checks the live mount ID, UUID and Btrfs subvolume and probes access as the actual SSH user. It preserves mount ownership, existing effective ACL rights, default ACLs, and all existing directory contents.

### Installer enrollment and recovery

After SSH pairing, the main installer offers the same-user Files helper and installs missing Python and ACL tooling through the existing Arch dependency workflow. Background jobs require a persistent user manager. The helper installer asks before enabling lingering. Updating an existing server requires the matching helper release. The app keeps confirmed and unconfirmed operation IDs and queries them while Files is active. It never resubmits uncertain deletes or moves.

Only Properties starts folder-size calculations. Persistent calculations can be cancelled there without affecting other job types. Transfers reports the last verified state. Android can show generic Files completion and recovery notifications according to the system channel settings.

New authorized storage mounts can be managed directly from their root. Legacy `Files` and `data` directories remain in place with their contents.

### Home-server findings

At the original storage inspection the paired SSH account was `strangeship` (UID and GID 1000). Root, Home, General Storage and Temp Storage all enumerated through native SFTP under that identity. The two data mounts returned only dot entries at inspection time. Both are Btrfs mounted read-write, with `root:root` mode `0755` mount roots and no additional ACL write access for the paired account. Home is owned by the paired user and writable. No evidence indicated an SFTP identity mismatch or a read-only Btrfs mount.

The previous client additionally marked every data volume read-only, inferred Home writability from generic mode bits, and used the entry route's location to gate mutations. A Home descendant opened from Root therefore behaved differently. Native SFTP v3 could not guarantee a no-overwrite rename or bind mutations to a mount, so the old UI omitted those actions. The old metadata sheet had no permission change implementation. Protected and hidden entries, and valid existing filenames rejected by the creation-name validator, could reduce the visible count. These findings are separate from the actual empty listings on the two inspected pools. The previous Go path allowlists apply to legacy HTTP clients only.

## Legacy HTTPS compatibility

Older Android builds use the existing NetBird HTTPS Files API. Its Go service remains available for their scoped listings and operations. It runs as `nexora` with that account’s Linux and systemd permissions.

## Storage authorization

Files discovers mounted, supported local filesystems from the service’s Linux mount table. With no policy, `/Storage/main` and `/Storage/secondary` are eligible in read-only mode while mounted. Btrfs member disks appear through their logical mounted pool. To expose other storage or enable a specific data directory for writes, supply an administrator-owned JSON policy. An explicit policy replaces the defaults. Use `[]` to disable all locations.

The legacy landing page uses System and Home overviews. Its Home overview is limited to explicitly authorized read-only directories under `/home/`. The legacy API returns mount and drive overview metadata separately from its opaque location IDs.

This example authorizes writes on the mounted main pool, a second mounted pool read-only, and a separate read-only configuration folder. Replace the example filesystem UUID with the actual one. Grant write permission only on the individual data directories the `nexora` account should modify.

```json
[
  {
    "mount_path": "/Storage/main",
    "name": "Main storage",
    "writable": true,
    "uuid": "ab1f9532-1c58-4d07-b147-e8f33ef745cc",
    "subvolume": "/main_pool"
  },
  {"mount_path": "/Storage/secondary", "name": "Secondary storage"},
  {"mount_path": "/", "path": "etc/nginx", "name": "Config"}
]
```

Each `mount_path` must be an exact mounted path. Supported data mounts can live below `/Storage`, `/mnt`, `/media`, `/run/media`, `/srv`, or `/data`. Relative `path` can narrow a read-only location. System access is limited to explicitly configured subtrees, such as a specific home directory, `/var/log`, `/etc/nginx`, or `/etc/httpd`. `name` can label a configured quick-access location such as Home, Documents, Pictures, Downloads, Config, Logs, Media, or Backups. Automatic shortcuts appear only for conventional directories the service can access within approved roots. `uuid` binds a writable location to its filesystem. Btrfs writes also require the configured mountinfo subvolume root, for example `/main_pool`. The service leaves writes unavailable if it cannot verify the filesystem or mount. When multiple approved locations refer to the same Btrfs data pool, the first accessible one in the policy wins.

For the systemd service, save the policy as `/etc/nexora/files.json`, owned by root and mode `0600`. Use a service drop-in with the exact authorized data mount only if it requires writes.

```ini
[Service]
LoadCredential=files.json:/etc/nexora/files.json
ReadWritePaths=-/Storage/main
```

The policy credential also works without `ReadWritePaths` for a read-only configuration. `ReadWritePaths` makes the path eligible for writes in the service’s mount namespace. Linux directory ownership, ACLs, mount flags, and the Files policy still apply. A separately started development server can supply `--file-roots /path/to/disposable-policy.json`.

## HTTP contract

Every route requires the existing administrator bearer session and uses the response framing of the main API. Location IDs are opaque. `path` is an exact slash-separated relative path. The empty string denotes a location’s root. Use the returned paths for navigation and keep values URL-encoded in queries.

| Method | Route | Parameters |
| --- | --- | --- |
| GET | `/api/v1/files/locations` | No parameters. Returns `locations`, `quick_access` and `storage_overview`. |
| GET | `/api/v1/files/list` | Query `location_id`, `path`, `sort` (`name`, `size`, `modified`), `descending` and `hidden` (`true` or `false`), plus an optional `cursor` from the previous page. Returns `directory`, `entries`, `next_cursor` and `writable`. |
| GET | `/api/v1/files/info` | Query `location_id`, `path`. Returns `entry`. |
| POST | `/api/v1/files/mkdir` | JSON `location_id`, parent `path`, and `name`. Returns `entry`. |
| POST | `/api/v1/files/rename` | JSON `location_id`, source `path`, and `name`. Returns `entry`. |

Location metadata includes `id`, `name`, `mount_path`, `fs_type`, `used_bytes`, `total_bytes`, `raid`, `read_only` and `system`. A verified filesystem UUID keeps an ID stable across a remount at the same path. Without a verified UUID, bookmarks can become unavailable after remount or reboot. Quick access entries contain `label`, `location_id` and `path`. Entry metadata contains `name`, `path`, `type` (`file` or `directory`), `size_bytes`, `modified_ms` and octal `permissions`. Files places directories before files and returns up to 100 entries per page from a sorted listing of up to 10,000 immediate children. A changed listing requires a refresh from the first page. There is no recursive scan.

`storage_overview.mounts` reports visible system mounts with `path`, `fs_type`, `total_bytes` and `used_bytes`. `storage_overview.drives` reports physical drive `name`, `model`, `size_bytes`, `mounts` and `partitions`. Each partition has a `name` and its known direct `mounts`, with an empty list when none is reported. Clients can omit the overview on older servers that lack this field.

Errors return a JSON `error` code such as `invalid_path`, `invalid_name`, `location_unavailable`, `not_found`, `read_only`, `permission_denied`, or `already_exists`. Mounted roots are checked against the current service mount namespace. Symlinks, nested mounts, special files, and conventional credential and database names are outside the browsing scope. Keep secrets outside authorized data directories. Rename uses the kernel’s no-replace operation. Files neither reads nor transfers file contents.
