# Nexora installer workplan

- [x] Keep the current Go backend, rootless Compose, monitoring, TLS pairing and NetBird firewall architecture.
- [x] Add a read-only host preflight, an interactive setup flow and maintenance actions for existing installs.
- [x] Keep disk formatting outside normal installer operation. Preserve filesystems, application data and server identity.
- [x] Verify local API activation and monitoring. Verify a newly provisioned administrator through trusted HTTPS.
- [x] Install and verify the same required components on Install, Update and Repair. Use eight stage milestones, a private log and a final pairing QR.
- [x] Record and recheck SSH enrollment on reruns, refresh installed helpers, and distinguish missing Btrfs capability from a failed setup.
- [ ] Run disposable Arch VM installation and reboot scenarios on x86-64 and AArch64, including interrupted setup, upgrades, repairs, repeated execution, varied Btrfs layouts, data preservation, existing NetBird and Podman, and phone pairing.

## Discover and Apps Updates

- [x] Pin lifecycle and recovery checks to the saved IPv4 loopback address and Compose project.
- [x] Discover compatible GitHub releases and check assets, configuration, migration requirements and runtime version.
- [x] Distinguish retained-data removal from typed deletion of a verified application directory.
- [x] Refresh the existing Discover helper and reconcile verified saved assignments through installer maintenance actions.
- [x] Let Start and Restore recheck ownership on the server and scope Podman cleanup to verified exited containers.
- [x] Verify GitHub release discovery, conditional caching and official release assets from a Linux worker using a disposable deployment record.
- [ ] Exercise fresh and upgraded Nexora, the real rootless Immich stack through HTTPS, release upgrade, deletion, reinstallation and reboot in a disposable Arch environment.

- [x] Reproduce the PostgreSQL rootless data-directory failure and repair verified service directories using the mapped user discovered from each reviewed image.
- [x] Prepare private application storage through the enrolled SSH account and refresh the helper during installer maintenance.
- [x] Persist fresh-install cancellation and retry cleanup of verified job-owned resources through the user manager.
- [x] Start the four pinned containers in a separate rootless Compose project, register a disposable account, upload and retrieve a test photo, and verify scoped Podman cleanup.
- [ ] Verify cancellation at each stage on disposable Arch RAID and standalone volumes, with phone disconnection and a worker or host restart.
- [x] Reproduce host-port loss after rootless worker exit, preserve detached Podman helpers and retain actual command outcomes by operation.
- [x] Show measured installation progress and cancellable activity on the app details page. Preserve existing data when cancelling before startup, restore or update changes begin.
- [x] Restore the verified Home-server loopback endpoint and confirm the original PostgreSQL container continued running.
- [x] Confirm that the prior worker reproduces the host port loss on another Start and that the database readiness probe succeeds with the reviewed PostgreSQL role.
- [x] Verify real Immich on two-device Btrfs RAID 1, including web readiness after detached worker exit, first-run registration, photo round trip, stop/start, restart and removal/restoration.
- [x] Reconnect over SSH and cancel separate, disposable worker jobs during download and after a real container starts. Verify the process, network and port are cleaned up and another operation is admitted.
- [x] Verify the authorized replacement NetBird HTTPS route for Immich's current application port using the Nexora application CA.
- [x] Activate the updated worker on Home-server, correct the Discover installer recovery arguments, and verify a production restart and HTTPS after worker exit.
- [x] Reproduce the fixed-name deployment worker collision and verify that a new operation unit can start while the previous service still owns a rootless forwarding process.
- [x] Deploy the unique-unit worker on Home-server and verify two consecutive live health-only jobs and the existing HTTPS endpoint.
- [ ] Exercise a complete Immich reinstall after cancellation, the complete native Update or Repair wizard, boot recovery, Android reconnect during an active install, phone browser trust and live release upgrades.

## Administrators and notifications

- [x] Migrate legacy credentials and sessions, add single-use administrator invitations, expose registered devices, and guard revocation.
- [x] Build durable server event history and per-administrator receipts, and connect the Android inbox and remembered-session delivery.
- [ ] Add protected producer receipts and verified Nexora actor attribution for private SSH helpers. Remaining sources include Discover, certificate operations, file transfers, and storage jobs.
- [ ] Exercise phone QR enrollment, notification permission and background delivery, cross-device state, native Arch upgrade, and protective shutdown on disposable hardware.

## Android refresh and terminal clipboard

- [x] Route read-only swipe refresh through a shared indicator and refresh only the visible feature. Keep retries and managed actions distinct.
- [x] Replace ConnectBot's built-in selection controls in the SSH Terminal with a rendered-grid overlay and contextual clipboard actions.
- [ ] Verify every paired screen on Arch and the terminal with real SSH history, keyboard changes, both orientations, and interactive workloads.

## SSH phone enrollment

- [x] Add an installer maintenance action for another phone, including mixed-case OpenSSH output and the Arch userdbctl provider.
- [x] Confirm phone key enrollment on Home-server through the installer.
- [ ] Verify a new Android Terminal session using the enrolled key.
