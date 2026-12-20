# Process actions over SSH

The Processes list uses the existing authenticated, read-only HTTPS endpoint. Android sends a selected action through a separate, host-key-verified SSH exec channel using the [configured Linux account and device key](ssh-setup.md). The fixed command is `/usr/local/bin/nexora-process`. There is no interactive terminal, command interpolation, signal parameter, background queue, privileged daemon or new HTTP mutation route.

The optional command runs as the signed-in Linux user. It grants no additional Linux permissions. It does not restrict what an operator can independently do with an existing shell. Keep the Nexora API account separate. The API needs no access to either the user's SSH private key or the helper.

## Opt in one workload

Use an existing non-root account with a local UID of at least 1000, excluding nobody. The server needs Linux pidfds, unified cgroup v2, an active systemd user manager and a local syslog receiver. Build from the repository root on Linux for the target architecture.

```sh
cd server
CGO_ENABLED=0 go build -o /tmp/nexora-process ./cmd/nexora-process
```

As a local administrator, install the verified build as a normal root-owned executable with mode 0755 at `/usr/local/bin/nexora-process`. Keep the installation path root-controlled. Do not add setuid, file capabilities, sudo rules or a service. Nothing is enabled automatically.

Each approved workload needs a dedicated, reviewed native executable. For example, for UID 1000 create the root-owned directories `/opt/nexora-workloads` and `/opt/nexora-workloads/1000` with mode 0755. Give that account a private allowlist by placing **only** reviewed workload binaries in its numbered directory. The parent `/opt` must also be root-owned and protected against group and public writes. Use unique regular files owned by root with mode 0755, no additional hard links, capabilities or special bits. Names must match `[a-z][a-z0-9_]{0,39}`. The helper rejects an invalid directory or more than 64 entries.

For a disposable example, install a separate copy of the OS sleep binary at `/opt/nexora-workloads/1000/delay` with those permissions. Run the following as the configured account in a session with its systemd user bus available.

```sh
systemd-run --user --scope --slice=app.slice --unit=nexora-workload-delay.scope /opt/nexora-workloads/1000/delay 300
```

Only the copy running in that exact scope is eligible. Ordinary sleep processes are unaffected. Never admit shells, interpreters, general command runners, session tools, services, package managers or storage utilities. Remove an admission to revoke it for subsequent requests. Review an executable again before replacing it.

## Authorization and wire format

Each call reads one JSON object of at most 2048 bytes from stdin followed by EOF. A read-only eligibility check uses the same target identity as a signal request.

```json
{"pid":1383,"start_ticks":4567,"boot_id":"86ef3e3b-093f-4150-bf98-4af5fdc8a7ef","action":"check","request_id":"75db0031-9c44-41d6-a19b-9e47e13fb8ea","administrator":"admin"}
```

The command accepts only `check`, `suspend`, `resume`, `terminate` and `force-terminate`. The four actions use SIGSTOP, SIGCONT, SIGTERM and SIGKILL respectively. It returns one object such as `{"result":"sent"}`. Other results are `allowed` for a check, `invalid_request`, `protected_process`, `permission_denied`, `process_changed`, `invalid_state` and `unavailable`. A successful signal submission does not establish exit. Observe a fresh snapshot before drawing conclusions. A lost SSH response leaves delivery uncertain. Do not retry automatically.

The helper opens a pidfd before inspecting the target. It validates the server boot, start ticks, real, effective, saved and filesystem UIDs, executable inode and exact cgroup path under the account's user manager. The scope must be `/user.slice/user-UID.slice/user@UID.service/app.slice/nexora-workload-NAME.scope`. Services, container scopes, login sessions, kernel threads and system processes are outside this policy. Use Services or Podman for managed applications. Name checks only add denials. Traced, privileged and zombie processes are excluded. Only a job-control stop permits resumption. A pidfd remains bound to the original process across PID reuse. There is no numeric kill fallback. Linux does not atomically lock executable or cgroup changes during a signal check, so only approve trusted workloads with stable roles.

For each valid action the helper submits a request and result to local syslog with the tag `nexora-process`. It records UTC time, SSH UID, administrator label, PID, start ticks, boot ID, operation and request ID. The SSH UID is the authenticated local identity. The administrator label is supplied by the client for correlation. The helper cannot independently verify an Android administrator session. It never logs the process environment or arguments. A missing audit sink blocks dispatch. Delivery of the final record is best effort if logging fails after a signal. The request ID correlates records and is not a server-side replay token.
