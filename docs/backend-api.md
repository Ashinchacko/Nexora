# Nexora API v1

Connect to the NetBird IPv4 address printed by the installer on TCP port 8443. The HTTPS server requires TLS 1.2 or later. The certificate contains the NetBird IP SAN and the optional NetBird DNS SAN. Android connects to the printed IPv4 address through the Android VPN network.

## Pairing

The terminal QR payload has three fields.

```json
{
  "version": 1,
  "address": "https://100.79.120.231:8443",
  "ca_fingerprint": "SHA256:<64 hexadecimal digits>"
}
```

Obtain the QR or manual values directly from the server owner's terminal. The server presents its leaf and public CA in the TLS handshake. Android compares the SHA-256 hash of the CA's DER encoding to the QR fingerprint, checks CA validity, uses that CA as the trust anchor for platform chain validation, and checks the paired IPv4 SAN. HTTPS hostname verification remains enabled. Pairing checks health and then retrieves the public CA over the verified HTTPS connection. Android saves the CA only after checking its fingerprint. Each later API connection checks the stored CA and the paired IP. A changed CA requires explicit pairing.

At startup Android verifies health before validating a remembered token through `/api/v1/auth/me`. A successful login uses `/api/v1/server` to retrieve the verified name and platform. The dashboard stays locked while connectivity or trust verification is pending. Active sessions are revalidated in the foreground and logout revokes the current session when the server is reachable.

A CLI client can use the CA certificate from the server owner's terminal with curl.

```sh
curl --cacert ca.crt https://100.79.120.231:8443/api/v1/health
```

When SSH is configured, the installer QR can include an optional `ssh` object with `port`, `username`, `host_key_algorithm` and `host_key_fingerprint`. The Ed25519 host fingerprint is an OpenSSH SHA-256 fingerprint. This metadata has no effect on HTTPS trust or authorization. The Android terminal connects directly to OpenSSH at the paired NetBird address. See the [SSH setup guide](ssh-setup.md).

## Endpoints

Successful responses use HTTP 200. JSON errors have an `error` field.

| Method | Path | Authorization | Result |
| --- | --- | --- | --- |
| GET | `/api/v1/health` | Public | `service`, `status`, and API `version` |
| GET | `/api/v1/tls/ca` | Public | The public CA as PEM, with media type `application/x-pem-file` |
| POST | `/api/v1/auth/login` | Public | `username`, bearer `token`, and `expires_at` as Unix seconds |
| GET | `/api/v1/auth/me` | Bearer | `username` and `expires_at` as Unix seconds |
| POST | `/api/v1/auth/logout` | Bearer | `{"revoked":true}` |
| GET | `/api/v1/metrics/cpu` | Bearer | Current CPU snapshot |
| GET | `/api/v1/metrics/cpu/history?range=5m` | Bearer | Recorded CPU utilization and package temperature |
| GET | `/api/v1/metrics/memory` | Bearer | Current RAM and swap |
| GET | `/api/v1/metrics/memory/history?range=5m` | Bearer | Recorded RAM and swap usage |
| GET | `/api/v1/metrics/network` | Bearer | Current inventory, counters and rates |
| GET | `/api/v1/metrics/network/history?interface=2&range=5m` | Bearer | Recorded rates for a current Linux interface index |
| GET | `/api/v1/storage/devices` | Bearer | Current disks, volumes, MD and Btrfs members, rates and observed events |
| GET | `/api/v1/storage/devices/history?id=<id>&range=15m` | Bearer | One device or member I/O series |
| GET | `/api/v1/server` | Bearer | Configured `name`, `platform`, API `version`, Linux `hostname` and nullable integer `uptime_seconds` |
| GET | `/api/v1/updates` | Bearer | Latest package check, advisories and Arch news |
| POST | `/api/v1/updates/check` | Bearer | Schedule a shared read-only refresh and return the current snapshot |

Login accepts `application/json` with `username` and `password`, within a 4 KiB request limit. Usernames are case-insensitive and contain 3–32 ASCII letters, digits, underscores, dots, or dashes, beginning with a letter or digit. Protected requests pass `Authorization: Bearer <token>`. Tokens expire after 24 hours and SQLite retains only their SHA-256 digests.

| Status | Codes |
| --- | --- |
| 400 | `invalid_request`, `invalid_range`, `invalid_query`, `invalid_interface_or_range`, `invalid_device_or_range` |
| 401 | `invalid_credentials`, `invalid_session` |
| 404 | `not_found` |
| 405 | `method_not_allowed` |
| 413 | `request_too_large` |
| 415 | `expected_json` |
| 429 | `login_rate_limited` |
| 500 | `server_error` |
| 503 | `cpu_unavailable`, `memory_unavailable`, `network_unavailable`, `storage_unavailable` |

The process accepts at most six login attempts per source IP per minute, forty across the service per minute, and two simultaneous Argon2id operations. Clients should honor `Retry-After` on HTTP 429. Login limits use the direct socket address.

The first administrator is provisioned locally. Account management, host operations, other telemetry, certificate renewal, and NetBird Management API access are outside this API version.

## System Updates

The update snapshot has a `status` of `checking`, `available`, `current`, `failed`, or `repository_unavailable`. `checked_at` gives the last successful package-check timestamp in RFC 3339 when available. `available_count` is nullable. `packages` provides `name`, `installed_version`, `available_version`, `security_fix`, and optional advisory severity and CVEs. The `security` object reports status, nullable `fix_count`, and `unfixed` packages. The `announcements` object reports status and official news items with `title`, `url`, `published_at`, and `requires_review`.

The check route accepts an empty body or `{}`. Concurrent requests reuse the same check, and manual refreshes share a cooldown. Failure states may include a retained package snapshot. Upgrades start and run through the fixed SSH helper with normal Linux authorization. [Arch System Updates](system-updates.md)

## Files

Authenticated Files routes are `GET /api/v1/files/locations`, `GET /api/v1/files/list`, `GET /api/v1/files/info`, `POST /api/v1/files/mkdir` and `POST /api/v1/files/rename`. The catalog reports approved mounts and read-only drive inventory. Directory operations are confined to approved mounted roots and use the existing service identity. See [Live Files setup and HTTP contract](file-management.md).

## Read-only storage

The inventory response includes `timestamp_ms`, `devices` and up to 64 recent `events`. Unsupported measurements are null. The server has no storage mutation routes.

- Device fields include `id` (opaque 32-character lowercase hex), `name` (kernel basename or Btrfs group identifier), `vendor`, `model`, `serial`, `kind`, `transport`, `system`, `removable`, `child_ids`, `capacity_bytes`, `unallocated_bytes`, `filesystems`, `health`, `raid`, `read_bytes_per_second` and `write_bytes_per_second`. Raw device and logical array capacity come from Linux 512-byte size units. Unallocated measures space outside known partitions and can include alignment and metadata.
- Each filesystem reports `type`, optional Btrfs `label`, `mounts`, `profile`, `total_bytes`, `used_bytes` and `available_bytes`. Multiply statfs blocks, blocks minus free, and available blocks respectively by the filesystem block size. Reserved and unavailable blocks can make used plus available smaller than total. Mounted usage is summed once per attributable filesystem. Bind mounts and Btrfs subvolumes share a row. Multi-device Btrfs groups own their usage separately from member disks. Usage stays unknown on unmounted volumes.
- Health reports `status`, `temperature_c`, `power_on_hours`, `wear_percent` and `warning` when available. If the fresh SMART summary has no temperature, the server can use the drive's Linux `drivetemp` or NVMe `temp1_input` reading. A temperature alone leaves SMART status unavailable. Drives without either reading have no temperature value.
- Multi-device Btrfs remains a logical volume. A matching single RAID profile for data and metadata populates the existing `raid` object with a Btrfs-prefixed level. Its capacity is the mounted filesystem total. Member I/O uses each backing device or partition. Kernel devinfo missing flags supply configured, present and missing counts. “All present” describes membership only. No MD slots, spares, scrub results or SMART status are inferred. Mixed profiles remain visible under filesystem details.
- MD reports `uuid`, `level`, `state`, `health`, `sync_action`, `configured`, `active`, `failed` (degraded slots), `spares`, `progress_percent` and `members`. Each member has `slot`, `device_id`, `io_id`, `name`, `state` and `capacity_bytes`. A partition may use a distinct I/O ID. Events contain `timestamp_ms`, `device_id` and `message` for observed changes since startup. No journal access.
- History requires one known device or member ID and one CPU range. It returns `id`, `timestamp_ms` and `samples` containing `timestamp_ms` and both byte rates. Every three seconds the sampler divides diskstats sector deltas × 512 by monotonic elapsed seconds. Zero is idle. Null breaks paths on new, reset or interrupted series. Up to 128 series share the volatile 24-hour ring, with 300 points per response. Inventory and filesystem refresh approximately every 15 seconds and on disk changes. MD refreshes about every six seconds.

## Network

Current returns `timestamp_ms`, `primary_index` (zero when unknown) and `interfaces`. Each entry has `index`, `name`, `type`, `link_status` (up, down or unknown), `addresses` (IPv4 and IPv6 prefixes), nullable `link_speed_mbps`, `total_received_bytes`, `total_transmitted_bytes`, `download_bytes_per_second` and `upload_bytes_per_second`. Totals last for the current kernel counters and can reset. Physical and overlay traffic can overlap.

History takes exactly one positive decimal interface index and one of the CPU ranges. Use the inventory index for the selected name. It returns `index`, `timestamp_ms` and chronological `samples` containing `timestamp_ms` and both rate fields. Null breaks the corresponding graph. Recreated interfaces start fresh. The shared volatile ring retains 24 hours and returns up to 300 points.

## Home identity

The authenticated server response retains the configured pairing name. Home uses the Linux hostname and OS release label cached at handler creation. Restart the service to pick up static changes. System uptime comes from the first /proc/uptime field on each request. The paired HTTPS address supplies the verified NetBird IP. CPU data stays on the shared metrics path. Old responses without hostname or uptime leave those fields unavailable.

## RAM and swap

The authenticated current response uses Unix milliseconds in `timestamp_ms`. Linux /proc/meminfo kB counts become integer bytes by multiplying by 1024. Missing or inconsistent measurements are null. Disabled swap has zero capacity and usage.

- `total_bytes` is MemTotal (kernel usable), `available_bytes` is MemAvailable, `free_bytes` is MemFree and `buffers_bytes` is Buffers.
- `used_bytes` is total minus available. `usage_percent` is 100 times used divided by total.
- `page_cache_bytes` estimates reclaimable cache as Cached + SReclaimable − Shmem. `applications_kernel_bytes` estimates the remainder after subtracting free, buffers and that cache from total. This separate breakdown includes shared memory in the remainder. Do not add it to used.
- `swap` contains `total_bytes` (SwapTotal), `free_bytes` (SwapFree) and `used_bytes` (their difference).
- History follows CPU range and window rules. Each sample carries `timestamp_ms`, `used_bytes` and `swap_used_bytes`. One three-second sampler retains 24 hours in RAM until restart or clock reversal. Responses select up to 300 points including gap markers.

## CPU monitoring

Both reads require the existing administrator bearer over the paired HTTPS connection. All times are server Unix milliseconds. A missing measurement is JSON null. A true idle reading is zero.

- The current response carries `timestamp_ms`, `utilization_percent`, `package_temperature_celsius`, `processor`, `load_average` and `threads`. Processor fields are `model`, `physical_cores`, `logical_threads`, `base_frequency_mhz` and `current_frequency_mhz`. The load keys `1m`, `5m` and `15m` describe task counts. Each thread has its Linux `id` and nullable `utilization_percent`. IDs need not be contiguous.
- History accepts one `range` parameter with value `1m`, `5m`, `15m`, `1h` or `24h`. The response has `timestamp_ms` for the window end and a chronological `samples` array. Each sample has `timestamp_ms`, `utilization_percent` and `package_temperature_celsius`. Use the timestamps to position points and break lines at null values. No simulated backfill.

## Power

- `GET /api/v1/power/status` returns verified host metadata, `boot_id`, `can_reboot`, `can_shutdown`, an optional single-use `request_id`, and the latest operation state. Requires administrator authorization.
- `POST /api/v1/power/reboot` and `POST /api/v1/power/shutdown` accept only a bounded JSON object with `request_id` from status. HTTP 202 acknowledges the operation. The outcome is not proven until a new boot is verified. A denied capability returns 403 and maintenance, invalid tickets or concurrent requests return 409.
- The status operation states are accepted, dispatched and failed. The operation record is in memory and the backend records acceptance in its journal. No pending command survives a backend restart. [Power setup](power-management.md)

## Systemd Services

- `GET /api/v1/services` requires an administrator bearer token and returns `{"services":[...]}`. Rows include `id`, `description`, `load_state`, `active_state`, `sub_state`, `unit_file_state`, nullable `enabled`, `masked`, `can_start`, `can_stop`, `can_reload`, derived `status`, optional `main_pid` and `activated_at` in Unix seconds, and `allowed_actions`. Detail uses the same inventory. An unavailable manager returns HTTP 503.
- `POST /api/v1/services/{id}/actions` requires an administrator and a JSON body of at most 1 KiB containing only `action`. Runtime verbs are start, stop, restart and reload. An explicit host allowlist and separate OS authorization are required. Unknown units return HTTP 404, denied actions return 403, busy or failed jobs return 409, and unresolved timeouts return 504. HTTP 200 confirms systemctl completed. The client then refreshes the inventory.
- Inventory caches for seven seconds. Running requires active/running, Failed requires failed, and Stopped requires inactive. Active/exited and intermediate states appear under All. [Local privilege setup](service-management.md)

## Processes

`GET /api/v1/processes` requires an administrator bearer token. It returns `timestamp_ms`, `total` and a `processes` array with `name`, `pid`, `start_ticks`, `owner`, `state`, nullable `cpu_percent` and nullable `rss_bytes`. The kernel comm name omits command arguments. The effective UID maps to a local account name where available and to its numeric string otherwise. Blank owner and null metrics indicate unavailable data.

`state` is the Linux code from field 3 of `/proc/<pid>/stat`. Running is `R`, sleeping is `S`, idle is `I`, stopped includes `T` and `t`, uninterruptible sleep is `D`, and zombie is `Z`. A missing field on an older backend or an unrecognized state appears as Unknown in Android. The inventory is read-only. [Linux process stat reference](https://man7.org/linux/man-pages/man5/proc_pid_stat.5.html)

CPU uses the change in user plus system ticks, monotonic elapsed time and the kernel tick frequency. One saturated logical CPU is 100%. New, replaced or reset processes and gaps over 30 seconds have null CPU readings. Resident bytes come from VmRSS. Samples are collected on demand and shared for 2.5 seconds between requests. The Android client bounds the response to 4 MiB.

## Podman and Apps

The administrator-only Podman endpoints delegate bounded, fixed operations over a local Unix broker. See [owner policy and operations](podman.md). Launcher entries are Android-private and have no server mutation endpoint.

| Method | Path suffix under `/api/v1/podman` | Scope |
| --- | --- | --- |
| GET | `/status` | Podman presence and configured owners with rootless flags |
| GET | `/containers`, `/services`, `/pods`, `/images`, `/volumes`, `/networks` | One context, sanitized resource array |
| GET | `/{containers,services,pods,images,volumes,networks}/{id}` | One sanitized resource |
| GET | `/containers/{id}/stats`, `/containers/{id}/logs`, `/services/{id}/logs` | Bounded snapshot or recent log entries |
| POST | `/{containers,services,pods}/{id}/{start,stop,restart}` | Explicit, allowlisted action and verified result |
| POST | `/containers/{id}/{pause,resume,remove}`, `/pods/{id}/remove` | Independent, enrolled resources |
| POST | `/{images,volumes,networks}/{id}/remove`, `/volumes/{id}/size` | Verified use and ownership checks |
| POST | `/images/pull`, `/volumes/create`, `/networks/create` | One typed `{"value":"…"}` body |
| GET | `/updates` | Latest check results, checking state and recent jobs for a context |
| POST | `/updates/check` | Request a check for one context or an optional exact container `id` |
| POST | `/updates/apply` | Start one verified job with query keys `context` and `id` |
| GET | `/jobs/{id}` | Last known job state |

Inventory and actions require exactly one `context` query value. Resource IDs are full Podman IDs, named volumes or concrete Podman-related unit names. Existing-resource actions accept an empty body or an empty JSON object. Updates report `all_checked`, `stale`, timestamps and a nullable `available_count`. Apply accepts one eligible container and returns a durable job with progress and bounded sanitized logs. Job states are `checking`, `downloading_and_restarting`, `checking_health`, `completed` and `failed`. The Android cache is session-scoped.

### Discover deployment transport

Discover uses the existing verified SSH connection and a fixed `/usr/local/bin/nexora-apps request` command. There is no deployment method on the Go HTTPS API. The enrolled Linux account accepts one bounded JSON request over stdin. `status` retrieves the authoritative server-side Immich job. `preflight` and `install` accept the reviewed [setup schema](../catalog/immich/setup-schema.json). `retry`, `start`, `stop` and `restart` require the exact recorded job ID.

Responses contain the current state, job ID, release, stage, safe status messages, compatibility and mount metadata where applicable, and a short stage log with observation timestamps. A secure application URL is returned only after successful HTTPS access checks. No database password or container environment is returned. The authenticated Podman inventory reports this deployment's service and associated containers. Independent lifecycle and auto-update actions are unavailable for those containers.
