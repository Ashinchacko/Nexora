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

Startup configuration remains visible through systemd's unit-file state. Perform enable and disable locally because systemd's unit-file authorization is broader than a single unit. Android shows Start, Stop and Restart only when the existing service policy supports the action. The legacy runtime API still accepts Reload for authorized older clients. Successfully completed one-shot services can appear as Completed in the Android list.

## Optional service log exports

The administrator may publish sanitized text for individually approved noncritical units. Create /var/log/nexora-services as root, owned by root with group nexora and mode 0750. Publish each reviewed export as a plain regular file named for the exact unit plus .log, for example local-test-worker.service.log. Set the owner to root, group to nexora, and mode to 0640. Refresh exports from a trusted local process by atomically replacing the file. Review the contents for credentials, tokens and personal information before making any log available. Do not add the API account to journal-reading groups.

Nexora reads up to the last 24 KiB through the authenticated, read-only service logs endpoint. The dedicated screen can refresh the published snapshot. Removing the file revokes access. For unsupported units the log action is omitted from the Android menu.

Systemd documents the distinct runtime and unit-file privilege checks. [Systemd D-Bus API](https://www.freedesktop.org/software/systemd/man/261/org.freedesktop.systemd1.html)
