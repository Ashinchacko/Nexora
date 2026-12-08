# Nexora — Android-first project workflow

## First milestone: one server, read-only

Open Nexora on an Android phone and see CPU usage, RAM usage and remaining space on the monitored filesystems of one Arch Linux server. The phone shows when the last reading was collected and distinguishes unavailable metrics from zero. Develop the phone UI against sample JSON before the server is ready.

**Data path:** Arch Bash collector → versioned JSON snapshot → authenticated, read-only API → Kotlin/Jetpack Compose dashboard. Prove the collector locally before wiring it to the app. Run collection on the host as an unprivileged systemd service/timer and publish snapshots atomically. The HTTP handler reads snapshots; it does not launch shell commands. Keep the server URL configurable so the app works over the LAN or NetBird and can later use WireGuard without a client redesign. Real-device connections use authenticated HTTPS with certificate verification and no public admin endpoint.

## Build order and ownership

| Stage | Owner | Dependency | Output and check |
| --- | --- | --- | --- |
| 1. Metrics contract | API architect (high effort) | None | Versioned payload and example snapshots, units and sampling semantics, freshness/error policy, and a documented `GET /v1/metrics` interface. |
| 2a. Host collector | Linux engineer (medium) | Contract | Unprivileged Bash collector, deterministic tests and live checks against Linux tools. |
| 2b. Telemetry API | API architect (high) | Contract | Fixture-backed API first; then wire it to the collector snapshot. Check authentication, stale/missing snapshot behavior, and safe deployment defaults. |
| 2c. Android dashboard | Android engineer (medium) | Contract | One native dashboard with refresh and last-update time. Test with shared fixtures first. Handle loading, unreachable server, stale readings and partial metrics. |
| 3. Integration checks | QA support (low); captain reviews | Collector, API and Android | Verify the collector-to-phone path and record test evidence, emulator/device coverage, and blockers. Review the final changes before calling the milestone done. |

The captain coordinates the contract, resolves cross-component issues, and handles integration decisions. Keep routine checklist, manual comparison and smoke-test work on the low-effort role. Collector, API and Android can proceed in parallel once the contract is agreed; only integration requires all three.

## Metric semantics

- **CPU:** Host-wide utilization from two `/proc/stat` samples. Document the sampling interval and how idle and I/O wait are counted; the number is not load average. Test the counter math with fixtures rather than expecting two live tools to sample at exactly the same time.
- **RAM:** Use `MemTotal` and `MemAvailable` from `/proc/meminfo`. Display used as total minus available and keep the payload in bytes.
- **Disk space:** Report total, used and available bytes and usage percentage per configured local mount. Make the treatment of reserved blocks and pseudo-filesystems explicit; use the available value for “space left.” Filesystem capacity is not physical disk health.
- **Missing/stale data:** Include the sample time in UTC and a version. Represent unreported metrics as unavailable, not zero. Keep valid values visible when one probe fails and flag stale data distinctly from fresh data.

## Milestone acceptance

- The collector emits valid versioned JSON locally without elevated privileges; CPU delta math and RAM/filesystem calculations pass fixtures, including partial and escaped-path cases.
- On a real Arch host, approximate live readings agree with local Linux tools when compared with the same definitions. Repeated collection does not block the API.
- The API rejects unauthorized requests and serves only read-only metrics. No arbitrary commands, direct Podman socket, or disk writes are exposed.
- Android renders the same fixture and a real host snapshot, and correctly handles unavailable or stale data. A verified build and an emulator or device run are reported separately from fixture-only checks.

## After v0.1

1. **Temperatures and drive inventory:** Add supported host sensors and a read-only block-device list; handle missing sensors explicitly.
2. **Disk health:** Add read-only SMART/NVMe data with a narrowly scoped host-side collector if privileges are needed. Distinguish reported failure from permission denied, unsupported hardware, sleeping drives, and unavailable readings. Don't run the API as root just to access drive health.
3. **Management features:** Plan mount changes, partitioning and formatting separately from inventory. Container actions, Arch updates, and desktop clients are later work. Before adding any action that changes the host, define the exact allowed operations, confirmation, audit trail and recovery steps.

## Planning and environment status

The AgentTeams plan is staged and requires approval. No code, services, or deployments were started by this planning pass. Java, Gradle, adb and sdkmanager were not found on this session's `PATH`, and `ANDROID_HOME` and `ANDROID_SDK_ROOT` were unset. Confirm the Android toolchain location or provision it before build/device verification. A Linux development smoke check is not a substitute for the target Arch host and phone test.
