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
| GET | `/api/v1/storage` | Bearer | Shared inventory with physical drives, logical volumes and MD arrays |
| GET | `/api/v1/storage/devices` and `/api/v1/storage/raid` | Bearer | Timestamped device and array lists |
| GET | `/api/v1/storage/{devices or raid}/{id}` | Bearer | Current device or array |
| GET | `/api/v1/storage/{devices or raid}/{id}/performance` | Bearer | Current read and write rates |
| GET | `/api/v1/storage/{devices or raid}/{id}/history?range=5m` | Bearer | Recorded read and write rates |
| GET | `/api/v1/storage/{devices or raid}/{id}/activity` | Bearer | Timestamped events observed by Nexora |
| GET | `/api/v1/storage/raid/{id}/members` | Bearer | Timestamped MD members and slots |
| GET | `/api/v1/server` | Bearer | Configured `name`, `platform`, API `version`, Linux `hostname` and nullable integer `uptime_seconds` |

Login accepts `application/json` with `username` and `password`, within a 4 KiB request limit. Usernames are case-insensitive and contain 3–32 ASCII letters, digits, underscores, dots, or dashes, beginning with a letter or digit. Protected requests pass `Authorization: Bearer <token>`. Tokens expire after 24 hours and SQLite retains only their SHA-256 digests.

| Status | Codes |
| --- | --- |
| 400 | `invalid_request`, `invalid_range`, `invalid_query`, `invalid_interface_or_range` |
| 401 | `invalid_credentials`, `invalid_session` |
| 404 | `not_found`, `unknown_storage_device` |
| 405 | `method_not_allowed` |
| 413 | `request_too_large` |
| 415 | `expected_json` |
| 429 | `login_rate_limited` |
| 500 | `server_error` |
| 503 | `cpu_unavailable`, `memory_unavailable`, `network_unavailable` or `storage_unavailable` |

The process accepts at most six login attempts per source IP per minute, forty across the service per minute, and two simultaneous Argon2id operations. Clients should honor `Retry-After` on HTTP 429. Login limits use the direct socket address.

The first administrator is provisioned locally. Account management, host operations, other telemetry, certificate renewal, and NetBird Management API access are outside this API version.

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

## Storage and RAID

The combined response contains `timestamp_ms`, `devices` and `arrays`. Use each object's opaque `id` in resource URLs. A current inventory entry must exist in the requested collection. Device paths and identifiers are display metadata. Empty inventory and member lists are JSON arrays.

- `capacity_bytes` is the raw block size for physical drives and the exported logical size for MD or device-mapper volumes. `unallocated_bytes` represents known space outside the partition table. Unmounted drives may have known block capacity with null filesystem readings.
- `filesystem_total_bytes`, `used_bytes` and `available_bytes` aggregate unique attributable filesystems. Filesystem counts use the kernel fragment size. Used is total minus free, available is the unprivileged available count, and reserved space is the difference between total and the sum of used and available. Filesystem entries include type, mount points and optional Btrfs allocation profiles. Bind mounts and Btrfs subvolumes count once. Multi-device Btrfs usage belongs to a separate logical volume. Filesystem usage on an array belongs to that array.
- Devices expose type, transport, model, vendor, identifier, system/removable flags and MD membership IDs as observed. Health is `healthy`, `warning`, `failing`, `unavailable` or `unknown`. Temperature, power-on hours, wear and critical warnings are nullable. Supported SMART readings may include `smart_observed_at_ms`.
- MD arrays expose level, state, member counts, current sync action and nullable progress. Members include the kernel slot when known, device ID when present and observed state. Missing configured slots may appear without device identity or capacity.
- Rates are obtained from consecutive `/proc/diskstats` counters in 512-byte sectors using actual elapsed time. History uses the CPU range names and returns `id`, `timestamp_ms` and up to 300 chronological `samples`. Rate fields are `read_bytes_per_second` and `write_bytes_per_second`. Null marks unavailable readings or a break. An observed idle rate is zero. MD rates and member rates are separate measurements.
- The server samples I/O every three seconds and refreshes mount, inventory and MD state about every 15 seconds. The shared process retains up to 24 hours of sampled history in memory. Activity returns `monitoring_since_ms` and `events` with `timestamp_ms` and `message`. It retains up to 100 recent events per tracked resource. A restart clears history and activity. Activity comes from observed storage transitions during monitoring.

All operations in this section are read-only. The optional SMART collector runs on its own ten-minute timer. See the server setup guide for availability.
