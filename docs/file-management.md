# Live Files

## Native SFTP on Android

Files connects directly to the paired server's OpenSSH SFTP subsystem over the Android NetBird VPN. It requires an active Nexora administrator session and Android screen-lock confirmation. It reuses the Terminal's Ed25519 key, Linux account, port and trusted host fingerprint. Files keeps its own SSH connection so browsing and Terminal can run side by side.

**Root filesystem** opens `/`. **Home** opens the initial directory returned by the authenticated SFTP subsystem. Named data volumes use the Go storage monitor for labels, mount paths, filesystem type, capacity and RAID mode. All directory entries and item metadata come from SFTP. OpenSSH enforces the account's Linux permissions. Existing favorites and recent-item controls use a new account-scoped store because the old HTTPS location identifiers cannot safely authorize SFTP paths.

Root and data mounts are read-only in the Android browser. You can create folders within Home if OpenSSH permits it and SFTP reports the same writable filesystem as the home root. The app disables rename because OpenSSH SFTP v3 and the JSch POSIX rename extension cannot guarantee a no-overwrite directory rename. SFTP pathname checks and a separate mount inventory also cannot atomically bind a write to a specific data mount. Use Terminal and normal Linux permissions for these operations.

The native browser supports absolute folder paths, pull-to-refresh, filename search and type sorting in addition to its existing navigation and layouts. Long-press enables selection. Regular files within Home and verified data mounts can be downloaded individually or in batches of up to 50 to an Android document provider. Downloads check the listed size and modification time before reading and recheck path and metadata after reading. The app stages each file privately and publishes to the selected provider after validation. A provider that rejects cleanup may retain a partial local document after a write error. Transfers are foreground-only, with a 512 MiB per-file limit, a two-minute SFTP content deadline, and manual retry after interruption. A picker may need to be reopened after the administrator session expires or the Files screen is recreated.

Text preview is limited to 256 KiB of UTF-8 and image preview is limited to 12 MiB with bounded decoding. Files are never executed. Properties show SFTP UID and GID, octal and symbolic modes, and the literal destination of a symbolic link. Directory size is calculated on demand. Subfolder search and size scans stop at filesystem boundaries, avoid link traversal, limit work to 64 folders, eight levels, and 4,096 entries, and label partial results. SFTP checks and metadata are snapshots. They do not guarantee file identity against concurrent replacement.

File creation, upload, rename, copy, move, duplicate, deletion, text editing, permission changes and ownership changes are outside the current graphical implementation. The application does not invoke privileged operations to work around these limits.

The browser shows symbolic links as metadata and does not follow them. It filters known sensitive credential locations and blocks navigation into `/proc`, `/sys` and `/dev`. These are app safeguards for accidental access. Linux permissions remain the server-side security boundary.

New installer-managed OpenSSH instances enable `internal-sftp`. Existing services are checked and preserved. If the installer reports an unavailable subsystem, have the server administrator review OpenSSH from the console, then use **Retry** in Files. See [SSH setup](ssh-setup.md).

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
