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
- History takes one opaque device or member ID and one monitoring range. Samples include read and write rates, mounted utilization and drive temperature when measured. Rates come from diskstats sector deltas × 512 divided by monotonic elapsed seconds. Inventory and filesystem refresh approximately every 15 seconds and on disk changes. MD refreshes about every six seconds.

## Network

Current returns `timestamp_ms`, `primary_index` (zero when unknown) and `interfaces`. Each entry has `index`, `name`, `type`, `link_status` (up, down or unknown), `addresses` (IPv4 and IPv6 prefixes), nullable `link_speed_mbps`, `total_received_bytes`, `total_transmitted_bytes`, `download_bytes_per_second` and `upload_bytes_per_second`. Totals last for the current kernel counters and can reset. Physical and overlay traffic can overlap.

History takes one positive decimal interface index and one monitoring range. Use the inventory index for the selected name. It returns `index`, window metadata, and chronological samples with both rate fields.

## Home identity

The authenticated server response retains the configured pairing name. Home uses the Linux hostname and OS release label cached at handler creation. Restart the service to pick up static changes. System uptime comes from the first /proc/uptime field on each request. The paired HTTPS address supplies the verified NetBird IP. CPU data stays on the shared metrics path. Old responses without hostname or uptime leave those fields unavailable.

## RAM and swap

The authenticated current response uses Unix milliseconds in `timestamp_ms`. Linux /proc/meminfo kB counts become integer bytes by multiplying by 1024. Missing or inconsistent measurements are null. Disabled swap has zero capacity and usage.

- `total_bytes` is MemTotal (kernel usable), `available_bytes` is MemAvailable, `free_bytes` is MemFree and `buffers_bytes` is Buffers.
- `used_bytes` is total minus available. `usage_percent` is 100 times used divided by total.
- `page_cache_bytes` estimates reclaimable cache as Cached + SReclaimable − Shmem. `applications_kernel_bytes` estimates the remainder after subtracting free, buffers and that cache from total. This separate breakdown includes shared memory in the remainder. Do not add it to used.
- `swap` contains `total_bytes` (SwapTotal), `free_bytes` (SwapFree) and `used_bytes` (their difference).
- History follows the shared range and window rules. It records used bytes and utilization percentages for RAM and swap.

## CPU monitoring

Both reads require the existing administrator bearer over the paired HTTPS connection. All times are server Unix milliseconds. A missing measurement is JSON null. A true idle reading is zero.

- The current response carries `timestamp_ms`, `utilization_percent`, `package_temperature_celsius`, `processor`, `load_average` and `threads`. Processor fields are `model`, `physical_cores`, `logical_threads`, `base_frequency_mhz` and `current_frequency_mhz`. The load keys `1m`, `5m` and `15m` describe task counts. Each thread has its Linux `id` and nullable `utilization_percent`. IDs need not be contiguous.
- History records CPU utilization and `temperature_celsius` in the same window. It prefers a measured package temperature and can use a core or CPU thermal zone when necessary. The separate `package_temperature_celsius` stays null when no package reading is available.

### Monitoring history windows

All four history endpoints accept `range=1m|5m|15m|1h|24h`. A request with only a range uses the latest window. To read an earlier window, send both `from` and `to` as positive UTC Unix millisecond timestamps spanning the requested duration. To refresh a live window incrementally, send `since` without `from` or `to`. Merge overlapping samples by timestamp and prune readings outside the latest window.

The response includes `window_start_ms`, `window_end_ms`, `earliest_timestamp_ms` when that resource has retained history, `interval_ms`, and a chronological `samples` array. The legacy `timestamp_ms` field is the window end. Chart positions use sample timestamps and the full returned window. Missing lanes and recording gaps remain visible as gaps. The absence of history is an empty sample array. A store read failure is HTTP 503 with `history_unavailable`.

The live sample intervals are one second, two seconds, five seconds, 15 seconds and five minutes for the five ranges in order. The most recent 24 hours retain one-second observations, and 15-second aggregates are retained for seven days. Queries use complete, aligned archived buckets where raw samples have expired and report the effective interval. Each sample may contain `sample_counts` for measured coverage, `min_values`, `max_values` and a `gap_before` bitmask. Lane order is CPU utilization, CPU temperature, CPU package temperature for CPU; RAM bytes, swap bytes, RAM percent, swap percent for memory; download, upload for network; and read, write, utilization percent, drive temperature for storage.

The unprivileged `nexora-monitor.service` starts at boot and writes to `/var/lib/nexora-data/monitoring.sqlite`. It works independently of the NetBird API and does not listen for requests. The backend installer verifies a new sample and preserves the database across upgrades. Data collected by the previous in-memory sampler is unavailable after that sampler has been restarted.

## Power

- `GET /api/v1/power/status` returns verified host metadata, `boot_id`, `can_reboot`, `can_shutdown`, an optional single-use `request_id`, and the latest operation state. Requires administrator authorization.
- `POST /api/v1/power/reboot` and `POST /api/v1/power/shutdown` accept only a bounded JSON object with `request_id` from status. HTTP 202 acknowledges the operation. The outcome is not proven until a new boot is verified. A denied capability returns 403 and maintenance, invalid tickets or concurrent requests return 409.
- The status operation states are accepted, dispatched and failed. The operation record is in memory and the backend records acceptance in its journal. No pending command survives a backend restart. [Power setup](power-management.md)

## Systemd Services

- `GET /api/v1/services` requires an administrator bearer token and returns `{"services":[...]}`. Rows include `id`, `description`, `load_state`, `active_state`, `sub_state`, `unit_file_state`, nullable `enabled`, `masked`, `can_start`, `can_stop`, `can_reload`, derived `status`, optional `main_pid` and `activated_at` in Unix seconds, and `allowed_actions`. Detail uses the same inventory. An unavailable manager returns HTTP 503.
- `POST /api/v1/services/{id}/actions` requires an administrator and a JSON body of at most 1 KiB containing only `action`. Runtime verbs are start, stop, restart and reload. An explicit host allowlist and separate OS authorization are required. Unknown units return HTTP 404, denied actions return 403, busy or failed jobs return 409, and unresolved timeouts return 504. HTTP 200 confirms systemctl completed. The client then refreshes the inventory.
- Inventory caches for seven seconds. Running requires active/running, Failed requires failed, and Stopped requires inactive. Active/exited and intermediate states appear under All. [Local privilege setup](service-management.md)

## Application Certificates

The application certificate manager uses a fixed native SSH helper. Status returns bounded application and endpoint records, public certificate metadata, a public CA and job receipts. Changes use interactive administrator authorization and a persistent server worker. The Go API has no certificate routes. [Install and verify private HTTPS](certificates.md)

## Podman and Apps

The administrator-only Podman endpoints delegate bounded, fixed operations over a local Unix broker. See [owner policy and operations](podman.md). Launcher entries are Android-private and have no server mutation endpoint.

| Method | Path suffix under `/api/v1/podman` | Scope |
| --- | --- | --- |
| GET | `/status` | Podman presence and configured owners with rootless flags |
| GET | `/containers`, `/services`, `/pods`, `/images`, `/volumes`, `/networks` | One context, sanitized resource array |
| GET | `/containers/{id}`, `/services/{id}`, `/pods/{id}` | One resource |
| GET | `/containers/{id}/stats`, `/containers/{id}/logs`, `/services/{id}/logs` | Bounded snapshot or recent log entries |
| POST | `/{containers,services,pods}/{id}/{start,stop,restart}` | Explicit, allowlisted action and verified result |
| GET | `/updates` | Latest check results, checking state and recent jobs for a context |
| POST | `/updates/check` | Request a check for one context or an optional exact container `id` |
| POST | `/updates/apply` | Start one verified job with query keys `context` and `id` |
| GET | `/jobs/{id}` | Last known job state |

Inventory and actions require exactly one `context` query value. Resource IDs are full Podman IDs or concrete Podman-related unit names. Context IDs remain part of resource identity even when another context presents the same ID or name. Mutation requests accept an empty body or an empty JSON object. Update and job state are fetched separately from routine inventory. A scoped check produces a partial result with `all_checked` set to false. Job states are `checking`, `downloading_and_restarting`, `checking_health`, `completed` and `failed`. Unknown data remains absent or null. The Android cache is session-scoped.

### Discover deployment transport

Discover uses the existing verified SSH connection and a fixed `/usr/local/bin/nexora-apps request` command. There is no deployment method on the Go HTTPS API. The enrolled Linux account accepts one bounded JSON request over stdin. `status` retrieves the authoritative server-side Immich job. `preflight` and `install` accept the reviewed [setup schema](../catalog/immich/setup-schema.json). `retry`, `start`, `stop` and `restart` require the exact recorded job ID.

Responses contain the current state, job ID, release, stage, safe status messages, compatibility and mount metadata where applicable, and a short stage log with observation timestamps. A secure application URL is returned only after successful HTTPS access checks. No database password or container environment is returned. The authenticated Podman inventory reports this deployment's service and associated containers. Independent lifecycle and auto-update actions are unavailable for those containers.

## Administrator invitations and device access

The local maintenance menu uses the installed binary as the unprivileged Nexora service account. The invitation QR extends the existing version 1 pairing object with `enrollment_token`. Pairing verifies the pinned CA, expected HTTPS address and NetBird route before redemption. The token is random, single use, revocable and expires after 20 minutes. SQLite stores its digest and consumes it in the same transaction that creates the administrator and first device. Existing administrator verifiers and sessions migrate in place.

- `POST /api/v1/auth/enroll` accepts `token`, `password`, `device_id`, and `device_name` over pinned HTTPS.
- `POST /api/v1/auth/login` accepts optional device identity fields. Older clients can still sign in. `GET /api/v1/auth/me` includes the immutable administrator ID.
- `GET /api/v1/admin/accounts` lists active and pending administrators and device state. Use `POST /api/v1/admin/remove` or `POST /api/v1/admin/revoke-device` with the current administrator's password for reauthentication. The server prevents removing the final active administrator.
- Nexora device revocation covers associated API sessions. Linux logins and OpenSSH device keys retain their independent authorization and revocation workflow.

## Server notification inbox

`GET /api/v1/notifications` returns the latest 100 notifications and unread count. `?after=<cursor>` returns bounded ascending changes, including read and dismissal updates, with `next_cursor` and `more`. `POST /api/v1/notifications/read` accepts a decimal string `id` and `read`, `acknowledge` or `dismiss`. Use `read_all` without an ID. Receipts synchronize per administrator, including across their devices. Unresolved important alerts cannot be dismissed. Inbox acknowledgement is separate from a Drive Protection decision, which uses the existing privileged, drive-specific workflow.

The Go service observes health, storage, Drive Protection, services, updates, backups, its certificate and observed NetBird connection changes while phones are disconnected. Android checks through the verified NetBird connection. A remembered, unexpired session allows WorkManager to check after the app closes. Delivery is best effort, with Android scheduling and notification permissions in effect. No cloud notification service is used.
