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
- 2026-12-20 Codex/ship-processes completed read-only process monitoring on codex/live-processes. Arch process comparison, Go checks, 157 Android tests and A015 live display verified.
- 2026-12-20 Codex/ship integrated live Services on codex/live-services. Arch API comparison, Go tests and 142 JVM tests passed. Runtime actions require separately approved host policy.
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
