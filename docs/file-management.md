# Live Files

The Files tab uses the paired administrator session over the existing NetBird HTTPS connection. It lists folders and file metadata and supports creating folders and renaming entries within their parent directory. The service runs as `nexora` and applies that account’s Linux and systemd permissions.

## Storage authorization

Files discovers mounted, supported local filesystems from the service’s Linux mount table. With no policy, `/Storage/main` and `/Storage/secondary` are eligible in read-only mode while mounted. Btrfs member disks appear through their logical mounted pool. To expose other storage or enable a specific data directory for writes, supply an administrator-owned JSON policy. An explicit policy replaces the defaults. Use `[]` to disable all locations.

The Files landing page has **System /** and **Home ~** entries. System shows system mount metadata, physical drives, partitions, and links to authorized locations. Home shows explicitly authorized read-only directories under `/home/`. An item in the drive inventory cannot be used as a directory. The server sends overview metadata separately from opaque location IDs. A private home directory requires its own scoped export before a Home folder appears.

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
