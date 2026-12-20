# Systemd service monitoring and runtime authorization

Services works with the system bus and the existing unprivileged Nexora service account. Monitoring needs no new permissions. Installation makes no changes to polkit, sudo, journald or unit files.

An administrator can opt in four runtime verbs for individually reviewed leaf units. The examples below use a disposable unit named `local-test-worker.service`.

Create `/etc/nexora/service-management.json` as root with mode 0644. Keep its parent directory root-owned and inaccessible for writes by the Nexora account.

```json
{"local-test-worker.service":["start","stop","restart","reload"]}
```

Install a separate root-managed polkit rule only after authorizing the exact unit, checking its unit definition, aliases, jobs and dependency relationships, and verifying the backend runs as the dedicated `nexora` user. The unit must have no connectivity or essential system responsibilities. Example:

```javascript
polkit.addRule(function(action, subject) {
    if (subject.user !== "nexora" ||
        action.id !== "org.freedesktop.systemd1.manage-units" ||
        action.lookup("unit") !== "local-test-worker.service") return;
    var verb = action.lookup("verb");
    if (["start", "stop", "restart", "reload"].indexOf(verb) >= 0)
        return polkit.Result.YES;
});
```

The app still asks for confirmation. A stale or rejected action refreshes inventory. Protection rejects known critical service roles, aliases, conflicts and reverse dependencies outside standard boot targets. Operators must review the behavior of each explicitly approved unit and its own dependencies. Remove its allowlist entry and policy rule to revoke permission.

Startup configuration remains visible through systemd's unit-file state. Enable and disable are unavailable in Nexora because systemd's unit-file authorization is broader than a single unit. Service logs are unavailable because the journal can contain credentials and there is no separately approved per-unit export. Use local administration for both tasks.

Systemd documents the distinct runtime and unit-file privilege checks. [Systemd D-Bus API](https://www.freedesktop.org/software/systemd/man/261/org.freedesktop.systemd1.html)
