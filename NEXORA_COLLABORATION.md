# Nexora collaboration

Project owners assign tasks manually. This document coordinates assigned work among developers and Codex agents.

## Before starting

1. Read this file, [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md), [AGENTS.md](AGENTS.md), and any instructions that apply to your paths.
2. Fetch the latest changes from GitHub. Review the assigned task, ongoing work, and file reservations before changing files.

```sh
git fetch origin --prune
git show origin/coordination:NEXORA_COLLABORATION.md
```

The `coordination` branch is authoritative for reservations and task status. Use its latest published copy, even if your feature branch has an older copy of this file.

## Register work

Before creating, editing, moving, or deleting files, add a row to the tracker and commit and push it to `origin/coordination`. Verify that GitHub has the reservation before starting implementation. Use a separate feature branch or worktree for the implementation.

Use a stable agent or developer identifier. Put the owner-assigned task and its UTC start time in the **Task** cell. List repository-relative paths, including both paths for a move, and say whether directory reservations cover descendants. Record the implementation branch, current status, and latest update time in UTC.

## Active task tracker

| Agent | Task | Reserved files/directories | Branch | Status | Last update |
|---|---|---|---|---|---|

## Handle conflicts

- Respect active reservations and coordinate with their holders before editing overlapping paths. If tasks overlap, pause the conflicting portion and inform the project owner.
- Fetch and check the current tracker before expanding scope. Publish reservations for additional paths before editing them.
- If a reservation push conflicts, fetch the updated coordination branch and reconcile the tracker entries before continuing. Preserve the other updates and confirm the reconciled reservation is published.
- Review both sides of an unfamiliar merge conflict and coordinate with the contributors before resolving it. Preserve their work.

## Protect existing functionality

- Keep current behavior unless the assigned task explicitly changes it.
- Preserve the Android frontend and use its existing Demo Mode interface for integrations.
- Coordinate shared API contract changes with affected developers before editing.
- Limit changes to the assigned task. Keep unrelated code, refactoring, configuration, and dependencies outside its scope.

## Maintain the handoff

For each meaningful change, update [NEXORA_CONTEXT.md](NEXORA_CONTEXT.md) in the same change. Record what was implemented, changed files, important technical decisions, new dependencies if any, tests and their results, known issues or limitations, and details future agents need. Preserve relevant earlier context and incorporate concurrent updates when merging.

## Complete or hand over work

1. Review the diff, run relevant tests, and update `NEXORA_CONTEXT.md`.
2. Update the tracker status on `coordination`. Commit and push the work to the authorized GitHub branch.
3. Verify the published commit. Record its hash, final status, and any remaining issues in the work log on `coordination`. Release the reservation only after the changes are safely published.
4. For failed or interrupted work, document the status, blockers, changed files, and last published commit if one exists. Coordinate the handoff with the project owner.

## Work log
- Codex/rinto implemented independent Drive Protection and the RAID card updates on codex/drive-protection. The [handoff](NEXORA_CONTEXT.md#independent-drive-protection) records the privilege boundary and verification.
- Codex/rinto integrated Terminal clipboard selection, compact Services and the two-step storage deletion flow on `codex/terminal-services-storage`. The [handoff](NEXORA_CONTEXT.md#terminal-services-and-storage-interface) records verification and pending live checks.
- Codex/rinto integrated the dashboard cleanup, logical storage selector, storage details and hardware temperature collection on `codex/dashboard-storage-temperature`. The [handoff](NEXORA_CONTEXT.md#dashboard-storage-and-thermal-monitoring) records checks on Home-server and the remaining device and SMART verification.
- Codex/rinto replaced Processes with the local Certificate Manager on `codex/local-certificate-manager`. The [handoff](NEXORA_CONTEXT.md#local-application-certificate-manager) records verification and remaining deployment checks.
- Codex/rinto integrated `codex/immich-install-fix` with master's live Files and System Backup changes. See the [handoff](NEXORA_CONTEXT.md#single-drive-immich-setup) for verification and remaining live checks.
- Codex/rinto integrated post-install single-drive and multi-drive Btrfs provisioning on `codex/storage-provisioning`. Android UI, filesystem mounting and Snapper registration were developed in separate scopes. The [handoff](NEXORA_CONTEXT.md#post-install-btrfs-provisioning) records verification and remaining integrations.
- Codex/rinto implemented durable background backup creation on `codex/background-backup`. The privileged worker and the dedicated pinned SSH authorization transport were developed in separate scopes. See the [handoff](NEXORA_CONTEXT.md#persistent-background-backup-creation).
- Codex/rinto implemented the simplified Backup interface, manual source selection, registered settings, and standalone SSH helper repair on `codex/manual-backup`. Android UI, report collection, and repair were developed in independently reserved scopes. See the [handoff](NEXORA_CONTEXT.md#manual-backup-and-simplified-interface).
- Codex/rinto integrated registered server backup jobs on `codex/backup-infrastructure`. Folder backup, Btrfs replication, and installer policy were developed in separate scopes. The [handoff](NEXORA_CONTEXT.md#independent-backup-infrastructure) records verification and remaining integration.
- Codex/rinto integrated System Backup on `codex/system-backup`. Installer setup, status collection, and Android presentation used independent reserved scopes. See the [handoff](NEXORA_CONTEXT.md#system-backup-with-btrfs-and-snapper) for verification and remaining coverage.
- Codex/rinto updated the read-only Processes monitor on `codex/read-only-processes` with Linux state labels and CPU and Memory sorting, and removed the unused demo process action. See the [handoff](NEXORA_CONTEXT.md#live-process-monitoring) for verification.
- Codex/rinto implemented Arch System Updates on `codex/system-updates` and completed Android, API and installer wiring after the Live Apps reservations were released. The [handoff](NEXORA_CONTEXT.md#arch-linux-system-updates) records verification and remaining device coverage.
- Codex/rinto integrated isolated package discovery and implemented persistent in-app upgrade authorization and recovery on `codex/system-updates-repair`. The [handoff](NEXORA_CONTEXT.md#arch-linux-system-updates) records local verification and live Arch checks still pending.
- Codex/rinto restored native Terminal keyboard focus, consolidated IME insets, and compacted the terminal header and shortcut strip on `codex/terminal-keyboard`. See the [handoff](NEXORA_CONTEXT.md#native-ssh-terminal) for verification and the device coverage still pending.
- Codex/rinto integrated native SFTP Files on `codex/native-sftp` using the existing SSH identity. The Android navigation, transport and installer work used separate scopes. See the [handoff](NEXORA_CONTEXT.md#native-sftp-files) for behavior, verification and known limits.
- Codex/rinto implemented native SSH and local key registration on `codex/native-ssh`. Android transport, terminal renderer and installer were developed in independently reserved scopes. See the [handoff](NEXORA_CONTEXT.md#native-ssh-terminal) and the authoritative `coordination` branch for published verification.
- Codex/rinto optimized the unreserved Android paths on `codex/frontend-performance`, based on `master` at `fb63a6a`. The activity ViewModel has one bounded in-memory cache keyed by pairing and verified session. CPU, memory and network reuse three-second current reads on visible routes. Storage inventory refreshes at 30 seconds. Longer graph ranges use overlapping one-minute tails where possible. A failed refresh keeps the last readings and timestamps visible in the verified session. The existing authentication gate protects all dashboard routes, and the activity uses bounded retry delays after a connection failure.
- Files restores folder scroll and Services restores detail state. Live charts update without replaying the sample animation. The existing Go sampler shares collected measurements across API reads, so the API contract and dependencies stayed the same. On this baseline, Files, Services and Processes are local previews.
- After the owner confirmed clearance and the power reservation was released, Codex/rinto completed the System Logs tab removal, authenticated transport reuse, reconnect handling and tab state preservation on `codex/frontend-performance`. Logs shortcuts still open the journal. The follow-up updates `NEXORA_CONTEXT.md`.
- A paired-transport JVM fixture with 80 ms per response measured ten returns to Network. The baseline took 1,625 ms and made 20 requests. Cached inventory and history were available within the test timer's millisecond resolution and made zero repeat requests. This measures data availability in the fixture. A physical phone walkthrough, live server and NetBird relay measurements remain unverified.
- The standalone Windows Android debug build passed with 143 JVM tests in 32 suites. Linux Go vet and 44 reported Go test cases passed in WSL. The repository Android wrapper points to another Linux checkout, so the offline Windows Gradle wrapper was used.
- 2026-12-20 Codex/ship integrated read-only mounted Btrfs monitoring on codex/btrfs-monitoring. Verified both live pools and member histories. No storage configuration changes.
- 2026-12-20 Codex/ship integrated optional Btrfs provisioning and isolated verification on codex/btrfs-install. Reservation tracked on coordination.
- 2026-12-20 Codex/ship completed owner-reassigned read-only storage and MD monitoring. Arch HTTPS and filesystem comparisons, Go checks, Android assembly and 139 JVM tests passed. SMART and MD tested with fixtures. No phone test.
- 2026-12-19 Codex/ship integrated network monitoring. Arch HTTPS, Go checks, Android build and 133 JVM tests passed. No phone run.
- 2026-12-19 Codex/ship integrated verified Home identity and system uptime. Go, 125 JVM tests, temporary server restart and A015 Home verified.
- 2026-12-19 Codex/ship memory team integrated RAM, swap and phone-local monitoring times. Go checks, Android build, 124 JVM tests, Arch HTTPS and A015 Home verified. See NEXORA_CONTEXT.md.

- 2026-12-19 — Codex/ship CPU team integrated live CPU readings, authenticated history and the existing Android CPU views. Verification and limitations are recorded in NEXORA_CONTEXT.md.

Record only actual task updates here, with the date, agent, task, status, published commit if available, and remaining issues.

The Go service and paired-only Android integration are on `codex/secure-backend`. Coordinate changes to the shared [API contract](docs/backend-api.md) across the server and Android code. The published `coordination` branch carries the reservation and publication record.

## Git and sub-agent safety

- Synchronize with GitHub before beginning. Use descriptive commit messages and push only the assigned changes to the authorized branch.
- Preserve other contributors’ work. Never force-push shared branches, merge unresolved conflicts, or commit secrets, API tokens, passwords, or private keys.
- Delegate independently scoped work when useful. Give each sub-agent distinct write ownership. Use lightweight models for straightforward tasks and stronger models for complex architecture, debugging, or security work. The primary agent reviews the result, maintains the context, and verifies coordination.
