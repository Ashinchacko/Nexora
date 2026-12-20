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
| Codex/ship-admin-files | Administrative Files, storage mount-root permissions and integration of published System-only Backup (2026-12-20 19:42 UTC) | Published merge of codex/raid-decommission and codex/files-transfer-recovery; deploy/files-sftp/, tests/files-sftp/, Android files/ and matching test directories (descendants); Android ssh/SshTransport.kt, NexoraApp.kt and MainActivity.kt (Files integration); deploy/storage/{storage_access,stage,pool}.py and deploy/storage-provision/{mounting.py,install.sh} and tests/storage-provision/mounting-test.py (access only); install.sh (Files/storage access only); docs/file-management.md, docs/storage-provisioning.md and NEXORA_CONTEXT.md (Files and storage access sections) | codex/admin-files-system-backup | In progress | 2026-12-20 19:42 UTC |
| Codex/raid0 | Post-install RAID 0 creation and deletion, started 2026-12-20 19:42 UTC | android/app/src/main/java/io/nexora/mock/raid/provision/StorageProvisioning.kt; android/app/src/main/java/io/nexora/mock/raid/ui/{LiveStorageProvision,RaidDeletionDialog,StorageViews}.kt; android/app/src/test/java/io/nexora/mock/raid/provision/StorageProvisioningTest.kt; deploy/storage-provision/{engine,mounting,decommission_inventory}.py; deploy/storage/stage.py (mkfs profile only); tests/storage-provision/{engine,images,mounting,decommission-images,decommission-inventory}-test.py; docs/storage-provisioning.md; NEXORA_CONTEXT.md (Storage handoff only) | `codex/raid-decommission` | Active | 2026-12-20 19:42 UTC |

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
- 2026-12-21 Codex/ship-raid-system-only continued the preserved implementation and published System-only Backup and compact storage provisioning at 9a3a5afc61e6d46d0163a5bc7e865eda34f6e986 on codex/raid-decommission. Go tests, vet, build, Android debug assembly and 217 JVM tests, 123 Python fixtures, installer and TLS fixtures passed. Verification used disposable storage and user systemd; actual retirement, device activation and reboot remain pending. Reservation released.
- 2026-12-20 19:30 UTC Codex/ship-files-admin published ca98635d4fe57afeb156cfb525610673b6a2f326 on codex/files-transfer-recovery. Installer enrollment, writable storage shortcut, folder-size cancellation, durable job reconciliation and notifications. Android debug assembly, 190 JVM tests, 52 Files fixtures, 35 storage fixtures, installer syntax and fixtures passed. Pinned NetBird SFTP Temp Storage and Temp-to-Home copy/move passed with disposable files. General Storage was unmounted. Final phone walkthrough and live helper rollout pending. Reservation released.
- 2026-12-20 Codex/ship-backup-master fast-forwarded master to 386f2cdeb530ae2c25bdce9c9e339ae84eaadbec with System, independent and background Backup and the Snapper verification fix. Go suite, vet, backend build, 190 Android JVM tests, Backup fixtures, real disposable systemd detach and Updates runner checks passed. Optional Restic and tmux fixtures were skipped. No host or phone rollout. Reservation released.
- 2026-12-20 Codex/ship-snapper-verify fixed Snapper CSV tag matching on codex/background-backup at 1ae5cac8dd2b086a5b9a9f788f8c673996c8a518. Installed the helper after 12 fixtures and a read-only check of the existing restore point passed. Preserved the historical job result and refreshed Backup metadata. Reservation released.
- 2026-12-20 Codex/ship-raid-rollout installed and verified the RAID helper on Home-server. Read-only review reached the A015. A separately submitted General_Storage job completed and the server retained its active API and Temp_Storage mount. Handoff published at 69d6ff6 on codex/raid-decommission. Reservation released.
- 2026-12-20 Codex/rinto published persistent background Backup creation on codex/background-backup at 770773c037830fb875359973c22bd279f2f2a621. Android debug build and 190 JVM tests, Go checks, and 50 Linux tests passed, including a disposable Restic restore and a real WSL systemd detach fixture. Live Arch Snapper, Btrfs replication, helper repair and paired Android sudo and NetBird recovery remain unverified. Reservation released.
- 2026-12-20 Codex/ship-raid-delete continued the reserved implementation and published guarded RAID decommissioning on codex/raid-decommission at 9fccf4fb271151b49d440aca84640ce1f1948092. Go tests, vet, static build, Bash syntax, 45 storage fixtures, Android debug assembly and 186 JVM tests passed. RAID 1 and RAID 10 signature removal tested only on disposable sparse files. Physical Arch and phone walkthrough pending. Reservations released.
- 2026-12-20 Codex/rinto published the simplified Backup interface and manual operations on codex/manual-backup at ef99338f1f24e4e38e764a5549cb162d008d6001. Android debug assembly and 183 JVM tests, Go checks, shell and unit syntax, and 43 Python backup tests passed, including a real disposable Restic restore. Live Arch helper repair, Snapper, Btrfs replication, Discover database backup and phone verification are pending. Reservation released.
- 2026-12-20 Codex/rinto published single-drive Btrfs and RAID provisioning on codex/storage-provisioning at 737ddf9be986f3f3bdcaa4958278214e4cc90346. Android debug assembly and 183 JVM tests, Go checks, shell and unit syntax, 29 provisioning and scrub fixtures and real sparse Btrfs image checks passed. Live Arch, reboot and paired Android verification, non-destructive disk import and application or backup picker integration remain pending. Reservation released.
- 2026-12-20 14:59 UTC Codex/ship-files-recovery verified 6c7032afa0b0bbc289892c86ad89ff35a44af1e1 on codex/files-transfer-recovery. Transfers, persistent jobs and storage access published. Debug build, 190 JVM, 49 Files and 35 storage tests passed. A015 installed and launched. Home-server helper hashes, mounts and job availability verified. Live picker, interruption and logout tests pending. Reservations released.
- 2026-12-20 Codex/rinto published the core backup infrastructure on codex/backup-infrastructure at 549077ad299e107107afb67e4af052fecf8623bc. Android debug assembly, 181 JVM tests, Go checks, unit and shell syntax, and 33 Python backup tests passed, including a disposable Restic restore. Discover-managed Immich and in-app restore remain pending. Live Arch, encrypted Btrfs replication and paired Android remain unverified. Reservation released.
- 2026-12-20 14:24 UTC Codex/ship-files-overhaul published 2fb340606480a223c0e90656a1f86b6d7c8e9798 on codex/files-overhaul. Android debug assembly, 182 JVM tests, 20 Linux fixtures and temporary Home-server Btrfs Home operations passed. Both data pools were inspected read-only and Go remained unprivileged. Permanent helper installation, physical Android and live systemd recovery remain unverified. Reservations released.
- 2026-12-20 Codex/rinto published Btrfs System Backup at 3bd4b4f301370ed728ae715b9cdd5ab4fd0e08aa on codex/system-backup. Android build, 181 JVM tests, Go checks, 9 installer, 5 collector, 6 operation and 13 update fixtures passed. Live Arch Btrfs, paired-device recovery and snapshot Files browsing remain pending. Backup reservation released.
- 2026-12-20 Codex/rinto published live Files browsing, properties, previews and downloads at 60e6be12cf25818321246b5f681717950a63553e on codex/live-file-management. Android debug assembly, 182 JVM tests and a disposable OpenSSH CLI fixture passed. Android-to-Arch verification and remote file mutations beyond Home mkdir are pending. The reservation is released.
- 2026-12-20 08:49 UTC Codex/ship-discover published and verified Immich Discover at d1d3768f0c2ccc3331dcfac25c00fd019675bbb1 on codex/discover-immich. Android debug assembly and 197 JVM cases, Go checks, 35 Apps Python tests, installer fixtures, official release asset verification, real Arch Compose configuration and isolated rootless lifecycle passed. Full Immich deployment, live backup, reboot and phone recovery remain unverified. No production rollout. File reservations released.
- 2026-12-20 08:45 UTC Codex/ship-checker verified 2bddac18de22fefec420c1c4bbfd83141b73851e on codex/isolated-update-checker. Cache migration fixed and activated on Home-server. Zero updates, advisory data and news available. NetBird restrictions verified. Go checks passed, Android build and tests up to date. A015 disconnected for final refresh. Reservations released.
- 2026-12-20 08:41 UTC Codex/ship-checker verified 3d193023e146b89d9b0e0fcaafc10c642431b5bf on codex/isolated-update-checker. Initial deployment rolled back on pacman sync failure. Corrected sandbox check passed on Home-server along with Go tests, vet and builds. Staged for interactive activation and phone verification. Reservations released.
- 2026-12-20 08:36 UTC Codex/ship-checker verified 9e3fe246a0030c8afae92f540430b6d4584ce49c on codex/isolated-update-checker. Go tests, vet, static build, Android assembly and 178 JVM tests passed. Temporary unprivileged Home-server checker verified cache, zero updates, advisory and news access. Staged for interactive activation. Installed service and phone refresh pending. Reservations released.
- 2026-12-20 Codex/rinto published the read-only Processes cleanup on codex/read-only-processes at 4dec1ab59b37d86053ef30270fa617fb3e24ecb1. Android debug assembly, 178 JVM tests, Go tests and vet, and the authenticated Linux procfs fixture passed. No Android device was attached. Processes reservation released.
- 2026-12-20 Codex/rinto published integrated Arch System Updates at 488a2cc17c8753e71327f673d9c010130def94ff on codex/system-updates. Android debug assembly, 177 JVM tests, Go tests and vet, static build, 20 installer and 9 TLS fixtures, 12 update runner fixtures and installer handoff checks passed. Real Arch upgrade, logind persistence and device recovery remain unverified. System Updates reservation released.
- 2026-12-20 07:59 UTC Codex/ship-process published and verified 936bf8d07e425555c02d3c2468e2fc0ad45f49be on codex/secure-process-control. Read-only monitoring and opt-in unprivileged SSH controls. Android debug build, 181 JVM tests, Go tests, vet, static builds and disposable signal tests passed. No deployment, live SSH, syslog delivery or phone walkthrough. Reservations released.
- 2026-12-20 07:54:33 Codex/rinto published independent Arch System Updates components at a4ef5918dc6e2f969f97e1c412c58d4cb0d0cdb7 on codex/system-updates. Android debug assembly and 177 JVM tests, Go tests and vet, Bash syntax and 12 offline job fixtures passed. Shared Android, API and installer integration awaits clearance. Live Arch upgrade and physical Android recovery remain unverified.
- 2026-12-20 Codex/ship-apps published Live Apps and authorized Podman management at a461321b2d4d2ed135fd7851d773709f87650044 on codex/live-apps-podman, retaining the published Terminal fix. Go checks, 188 JVM tests, Podman installer fixtures, systemd verification and disposable rootless lifecycle passed. Live Quadlet and registry apply, rollback, and phone walkthrough remain unverified. Reservations released.
- 2026-12-20 Codex/rinto published the native Terminal keyboard and IME fix on codex/terminal-keyboard at f88124797a6aa334a343ca1c4b0762b344da0fec. Android debug assembly, 175 JVM tests and offline API 37 Gboard checks in gesture and three-button navigation passed. Live SSH and remote PTY behavior remain unverified. Terminal reservation released.
- 2026-12-20 Codex/rinto merged native Android SFTP Files into master at 29fed9c9659fe726a1b0761b686de1449d8e2051. Android debug build, 175 JVM tests, Linux Go vet and 70 Go cases, and five disposable installer fixtures passed. Live Android-to-Arch SFTP remains unverified. SFTP reservation released.
- 2026-12-20 Codex/rinto published native Android SFTP Files on codex/native-sftp at 3a3c3774412ed6810f2b8ddfd4a9bc1ff7929db7. Android debug build, Linux Go checks and disposable installer fixtures passed. Live Android-to-Arch SFTP remains unverified. SFTP reservation released.
- 2026-12-20 Codex/ship-process-fix published a0eb16d18f798d8ca4b4a644250cdc645e9d636d and deployed the read-only process metrics correction. Verified CPU and RSS for all 198 sampled rows. Reservation released.
- 2026-12-20 Codex/rinto published native Android SSH and Arch key setup on master at fbaa4fca43038df3fae60db34223380a4e0f5811. Android debug build, Linux Go checks and disposable installer fixtures passed. Live phone-to-Arch SSH and service activation remain unverified. SSH reservation released.
- 2026-12-20 Codex/ship-services-processes integrated live System Services and Processes into master at 5a7848bb6c3c5613e22de42550e80f33c71f2807. Go tests, vet, backend build, Android debug assembly and 166 JVM tests passed, with no rollout. Integration reservations released.
- 2026-12-20 Codex/ship-files-master integrated the verified live Files backend and Android Files, System and Home views into master at 44d576da31d9ed70392ea69301b4013ebfe66f30. Full Go suite, vet, backend build, Bash preflight and 161 Android JVM tests passed. No rollout. Files reservations released.
- 2026-12-20 Codex/ship-power published Power on master at d70268410c58b308d4a76011ac801a46ec06de2c while preserving the frontend cache and Logs tab removal. Go, installer and 148 Android JVM tests passed. No server rollout. Reservations released.
- 2026-12-20 Codex/ship-files-views published the System and Home Files views at c90a8281df66237c72e3c8eeeb6cb83737536ffc on codex/files-storage-views. Go tests, vet, backend build, Android debug assembly and 158 JVM tests passed. Device and deployment verification pending. Files reservations released.
- 2026-12-20 Codex/ship-power published graceful server power on codex/live-power at a4d7b1363c561bae877378aecf195118e688eb7b. Go, installer fixtures, exact policy scope and 160 Android JVM tests passed. Read-only Arch startup check passed. No VM or live power action. Reservation released.
- 2026-12-20 Codex/rinto published unreserved Android caching, incremental graph updates and navigation state retention on codex/frontend-performance at 8057218c7f4897ecb10b9f80d1c443a52e4ddf50. Debug APK, 143 Android JVM tests and 44 Go cases passed. The 80 ms response-delay fixture reduced ten Network returns from 20 requests and 1,625 ms to zero repeat requests and immediate cached data. Phone and live NetBird measurements are pending. The System Logs tab removal and shared auth and navigation draft stay local pending owner clearance for the Power reservations. Released this task's independent Android reservation.
- 2026-12-20 Codex/ship-deploy deployed the 1918dff Files and Processes backend as the enabled Nexora service on Home-server, preserving pairing and administrator records. Published the installer and service compatibility changes on codex/files-deployment at 3a32835b5021417789e2a3d1abf437c74c17f664. NetBird HTTPS/auth, both read-only pools in the corrected sandbox, and 20 installer fixtures passed. ADB disconnected before post-fix phone verification. Reservations released.
- 2026-12-20 Codex/rinto published an independent read-only storage implementation on codex/storage-monitoring at 0b22257335ea0aea8ac4edbe45815e099dd775ca. Android debug build and 137 JVM tests, Linux Go checks, WSL inventory comparison and SMART unit validation passed. Target Arch hardware and paired phone verification remain pending for this branch. The existing master implementation at 08e488b and its reservation release are recorded below.
- 2026-12-20 Codex/ship-processes published live read-only Processes on codex/live-processes at 1918dff0be22bb82108d8cb0627471c835917bb0. Arch comparison, Go checks, 157 JVM tests and A015 live display verified. Reservations released.
- 2026-12-20 Codex/ship-files published the live Files manager on codex/live-files at c39b86d55c2e54dad29d09ab9de6bf32f7aa2d4f. Android debug assembly and 154 JVM tests, the full Go suite, vet, and backend build passed. Go file mutations used disposable directories. Live Arch deployment and phone verification remain pending. Reservations released.
- 2026-12-20 Codex/ship published Services on codex/live-services at fcc3d901cb468106a1094bceb6c250a7ace8b455. Arch inventory matched systemctl, 142 JVM tests passed and owner confirmed the A015 screen. Runtime policy and live actions remain unconfigured. Reservation released.
- 2026-12-20 Codex/ship published Btrfs monitoring on codex/btrfs-monitoring at fb63a6a. Verified both pools, Go checks and Android build plus 140 JVM tests. Temporary backend only. Reservation released.
- 2026-12-20 Codex/ship published CPU tab and drive temperature follow-up on codex/monitoring-readings at 39a5869b525fb5091117b50e914a9b126467b21e. Android debug assembly, 154 JVM tests, Go build, full Go tests and vet passed. A015 detected without a device walkthrough. Live Arch sensor verification and deployment pending. Reservation released.
- 2026-12-20 Codex/ship published optional Btrfs setup on master 864c5bc. 35 Python tests, installer fixtures and sparse RAID1 and RAID10 images passed. Real mounts and fstab changes remain untested. Reservations released.
- 2026-12-20 Codex/ship published read-only storage and RAID monitoring on master 08e488b. Arch HTTPS, Go checks, Android assembly and 139 JVM tests passed. MD and SMART fixture-tested. No phone run. Storage reservations released.
- 2026-12-19 Codex/ship published master 4675b78. Network rates verified on Arch, Go and 133 JVM tests passed. Reservations released.
- 2026-12-19 Codex/ship published Home identity on master 2af88ed. Go checks, restart, 125 JVM tests and A015 Home verified. Released dashboard reservation.
- 2026-12-19 Codex/ship memory team published master 88efb31 with RAM, swap and phone-local monitoring times. Go checks, Arch HTTPS, Android build, 124 JVM tests and A015 Home passed. Full-day history tested with fixtures. Reservations released.
- 2026-12-19 Codex/ship CPU team published master e13de8c44d3e80656f00d51f78baaf9977847805 and released CPU reservation. Hardware verified on Arch and A015. Race detector unavailable without cgo.
- 2026-12-19 Codex/ship released the Android reservation after verifying Rinto’s implementation on master at 020f65f. Discarded duplicate local work at owner request. No competing implementation published.

- 2026-12-19 Codex/ship fast-forwarded master to 2822b61 and took over the stopped Android task with owner approval.

Record only actual task updates here, with the date, agent, task, status, published commit if available, and remaining issues.

- 2026-12-19 11:00:27 UTC — Codex/rinto published Stage 3 on codex/secure-backend at `2822b619e35a79256fb4919ed7280c3429a6720b`. Released the file reservation. Go, Android JVM, emulator smoke checks, installer fixtures, systemd verification and isolated Linux network checks passed. Target Arch installation, boot/reconnect with NetBird and phone QR pairing/sign-in remain unverified.

## Git and sub-agent safety

- Synchronize with GitHub before beginning. Use descriptive commit messages and push only the assigned changes to the authorized branch.
- Preserve other contributors’ work. Never force-push shared branches, merge unresolved conflicts, or commit secrets, API tokens, passwords, or private keys.
- Delegate independently scoped work when useful. Give each sub-agent distinct write ownership. Use lightweight models for straightforward tasks and stronger models for complex architecture, debugging, or security work. The primary agent reviews the result, maintains the context, and verifies coordination.
