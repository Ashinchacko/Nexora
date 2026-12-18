# Secondary demo surfaces

All composables are public in `io.nexora.mock.extras`, inherit the Material 3/Nexora Monochrome theme, and accept the **same shared** `DemoRepository` instance as the dashboard/system screens. No shell/root scaffold changes were made.

```kotlin
@Composable fun DemoProcessesScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoHardwareScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoJournalScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoAppsScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoTerminalScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoFilesScreen(repository: DemoRepository, modifier: Modifier = Modifier)
@Composable fun DemoPowerSheet(repository: DemoRepository, onDismiss: () -> Unit, modifier: Modifier = Modifier)
```

- Processes: name/user/PID search, CPU/memory/PID/name sorts, resource details, explicit confirmed simulated termination. A service-backed process updates its shared service and journal.
- Hardware: inventory, drive models, typed current CPU frequency/temperature, Linux-style load averages, balanced memory components.
- Journal: shared live repository entries, unit/host/severity/text filters, UTC ISO timestamp range fields, scrollable selectable messages. Live switch pauses the journal snapshot; resuming receives current entries and follows newest at the top. Empty results are explicit. Invalid ranges show a validation message.
- Apps: container search, image/ports/resources/restart detail, only applicable start/stop/restart/pause/resume actions. Stop requires confirmation. All operations publish shared state and journal events.
- Terminal: a closed `DemoVerb` Kotlin sealed interface. Supported input: `help`, `status`, `services`, `processes`, `containers`, `journal`, `files`, `cat <demo-path>`, `tick <1–3600 seconds>`. `parseDemoVerb` rejects shell syntax and unknown verbs; `runDemoVerb` reads only in-memory state except explicitly advancing simulation time. No shell/process/file/network APIs exist. The transcript is selectable, scrollable, bounded and clearable.
- The old read-only `DemoFilesScreen` is retained only as an unmounted reference. The main Files destination now uses the [persistent workspace](../files/ui/INTEGRATION.md); it does not use the terminal’s fixed in-memory file fixture.
- Power: modal sheet with only state-applicable wake/reboot/shutdown, followed by a second explicit simulation confirmation. Result is visible; cannot affect the real host/device.

## Additive telemetry

`MetricSample` gains trailing default-null fields, preserving old constructors:

```kotlin
val memoryCacheBytes: Long? = null
val memoryBuffersBytes: Long? = null
val memoryFreeBytes: Long? = null
val cpuFrequencyMhz: Double? = null
val loadAverage: LoadAverage? = null
// LoadAverage(oneMinute: Double, fiveMinutes: Double, fifteenMinutes: Double)
```

In this synthetic model `memoryUsedBytes` excludes cache/buffers; known values satisfy `used + cache + buffers + free == host.ramBytes`. Components are not duplicated within used. CPU frequency is MHz. Load averages are steady-state exponentially smoothed synthetic runnable/uninterruptible **task counts**, with 1/5/15-minute time constants; they are not CPU utilization. This implementation models a periodic task queue analytically, independent of CPU percentage. All new metrics remain null during sensor gaps and off-host samples. A zero-utilization current sample can validly have nonzero historical load average.

`DemoExtrasTest` covers closed terminal grammar/shell rejection, in-memory reads, explicit tick semantics, implied file parents and previews, balanced memory, load semantics, and unavailable values. Existing repository/chart tests remain unchanged.
