# Offline shared demo API

Create **one** `InMemoryDemoRepository()` at the application composition root and pass it to every feature as `DemoRepository`. Never create one per destination. Existing Foundation/profile persistence and bundled fixture are intentionally untouched. Repository state is volatile; process recreation resets the demo. No credentials, commands, network, device data, filesystem reads/writes, permissions or privileged APIs are involved.

```kotlin
val demo: DemoRepository = InMemoryDemoRepository()
// Compose: val state by demo.state.collectAsStateWithLifecycle()
// Events: val result = demo.serviceAction("nginx.service", ServiceAction.Restart)
// Show result.message, marking it explicitly as simulated.
```

## Time, ticker, history

`InMemoryDemoRepository(clock: DemoClock = FixedDemoClock, seed: Long = 5600L)` accepts `DemoClock { instant }`. It samples that clock once, then uses explicit simulation time. Default time is 2026-12-08T14:50:00Z. Host boot time begins three days earlier. Seed and time reproduce identical data, independent of wall clock.

`advance(seconds: Long = 5)` advances 1–86400 seconds per call. Startup contains 1441 one-minute samples spanning exactly 24 hours. Subsequent samples arrive every five simulation seconds (plus the exact endpoint); rolling history retains at most 24h / 17281 samples. `current` is the latest sample. Aggregate CPU fields stay empty. CpuMetrics supplies authenticated CPU data separately. Preview samples expose RAM bytes used, swap bytes used, NIC RX/TX and physical drive read/write **bytes/second**. `Rate.readBytesPerSecond/writeBytesPerSecond` mean RX/TX for network series. Every sample has a timestamp; null is unavailable, including deliberate sensor gaps; zero is real. Do not filter nulls before drawing a continuous line: break the path. Histories have stable NIC/drive keys, even when unavailable.

For lifecycle-driven live ticks, the concrete implementation has `startTicker(scope, intervalMillis = 5000): Job`. Start exactly once in an owned scope and cancel that job/scope with its owner. There is no global/background worker. Alternatively call `advance()` from a lifecycle-owned coroutine. Never tick separately per screen.

## State fields

- `host`: Arch Linux, 16 GiB RAM, 8 GiB swap, boot time.
- `interfaces`: three NICs with link/address/capacity and cumulative RX/TX counters; addresses are documentation-only ranges.
- `drives`: four physical drives, decimal manufacturer capacities, model/media/temperature/health/standby. Not mounts or partitions.
- `partitions`: reference drive IDs; sizes never exceed the physical drive.
- `filesystems`: reference partition IDs or null for tmpfs; capacity/used/available bytes. Known used + available = total. Archive readings are explicitly unknown; tmpfs used is explicitly zero.
- `mounts`: seven paths with filesystem IDs and device names. Resolve with `state.filesystem(mount)` and `state.drive(filesystem)`; pseudo-filesystems have no physical drive.
- `services`: 30 units, descriptions, status enum, enabled/masked/reload capability, PID, memory/CPU, timestamp, restart counter, user, fragment path, dependencies, editable unit text, exit status.
- `processes`: PID/name/user/resources/service relationship. Stopping service-backed processes changes the shared service status too.
- `journal`: timestamped, priority-tagged, monotonically identified entries, capped at 500; `state.logs(unitId)` filters.
- `containers`: image, ports, runtime state/resources and restart count.
- `files`: static simulated browser entries/previews; not paths read on the actual host.
- `hardware`, `updates`, `backup`: shared inventory, update availability/packages/check time, backup attempts/success/destination/size/health.
- `powerState`: `Running` or `Off`; `generation` increments on published changes.

## Mutations (all synchronous, atomic, in-memory only)

All operations return `OperationResult(success, message)`. Rejected operations do not publish changed state. Callers should show the message rather than assuming success.

- `serviceAction(id, ServiceAction)`: Start, Stop, Restart, Reload, Enable, Disable, ResetFailed, Mask, Unmask. Reload requires a running reloadable service. ResetFailed requires failed state. Mask blocks start/restart/reload/enable but does not implicitly stop the current process. Enable/disable affect next simulated boot, not current runtime. Successful actions update logs, and runtime actions reconcile process/PID state.
- `saveUnit(id, text)`: validates size/text, [Unit], [Service], nonempty ExecStart and directive structure. Saves only the string and logs a simulated daemon reload; never executes any directive. This is lightweight demo validation, not a complete systemd parser.
- `stopProcess(pid)`: stops only a demo process; a service-owned PID also stops that service.
- `containerAction(id, ContainerAction)`: Start stopped, Stop running/paused, Restart running/paused, Pause running, Resume paused. Restart increments the counter.
- `power(action, confirmed = false)`: Reboot, Shutdown, Wake. **UI must show an explicit simulated confirmation** before passing true. Shutdown stops all demo services/processes/containers. Reboot/wake start enabled unmasked services, stop containers, and set boot time. Off-host ticks yield missing telemetry, not zero. No actual power API exists.
- `storageAction(driveId, action, confirmed = false)`: CheckHealth returns existing simulated health and logs a check; Standby/Wake require confirmation. Standby is refused for mounted media. No destructive storage operations exist.
- `applyUpdates()`: replaces known available packages/counts with explicit zeros and appends a journal entry. No package manager runs.
- `runBackup()`: starts the backup demo service, transitions previous failure to Healthy with current timestamps, finishes service stopped, appends logs; copies no data.

## Verification

Offline Gradle `:app:testDebugUnitTest :app:assembleDebug` passes using the existing Android Studio JBR and SDK. `DemoRepositoryTest` covers deterministic seeds, day-spanning history/gaps/zero/null/bounds, capacity relationships, shared service/process/journal/unit transitions, containers, confirmation guards, mounted-media protection, updates, backup and soft power. No emulator or device installation is needed.
