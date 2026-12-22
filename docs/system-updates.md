# Arch Linux System Updates

This feature uses the existing Nexora administrator session and NetBird pairing. The Go HTTPS API exposes read-only checks. The Updates page uses a separate pinned native SSH session for upgrade authorization, status and package-manager responses.

## Package checks

The existing HTTPS backend stays on loopback and NetBird. Package checks run in `nexora-update-checker.service`, a separate unprivileged process using the same installed executable with `-mode update-checker`. Its dynamic Linux user has no capabilities, administrator database, pairing credentials or sudo rights. It needs outbound access to configured package mirrors, DNS, the Arch Security Tracker and Arch news. It does not listen on any IP port.

The checker uses a separate pacman database under its private systemd state directory. It reads the resolved configuration with `pacman-conf` and omits only `DownloadUser` in a temporary private copy. This prevents pacman from trying to change ownership to the host's alpm account inside the service sandbox. Downloads stay under the unprivileged checker identity. The host configuration, mirror list, signature requirements and SSH upgrade command stay unchanged. Only after a successful metadata sync through fakeroot does the checker run `checkupdates --nosync --nocolor` against that database. It writes the last result atomically to `/var/lib/nexora-update-checker/system-updates.json` and reloads it on restart. The API reads a bounded snapshot through `/run/nexora-update-checker.sock`, a systemd-owned Unix socket with mode 0600 for the nexora account. Each connection accepts one fixed byte, R for read or C for a refresh request. No package names, paths, URLs or commands are accepted. The existing authenticated GET and POST routes and phone UI stay unchanged. An unavailable checker returns HTTP 503. There is no direct internet fallback in the API.

Manual refresh has a 15-second cooldown. Failed checks retry after 30 minutes. A successful empty result is distinct from a failed check. The last successful package list and timestamp remain available after a failed refresh. Requests share one check. The service schedules checks about every six hours.

The checker downloads the official Arch Security Tracker JSON over HTTPS and passes the verified response to `arch-audit`. It reads installed versions with `pacman -Q` and compares installed, fixed and offered versions using `vercmp`. Counts are per package within each category. A package can appear in more than one category when its CVEs have different fixes. Coverage is limited to the Arch Security Tracker's data. Recent manual-intervention notices come from the official Arch news feed. Security and announcements have separate last-success timestamps and show retained data as stale on fetch failure. A missing source cannot produce a zero count. [checkupdates manual](https://man.archlinux.org/man/extra/pacman-contrib/checkupdates.8.en) · [arch-audit manual](https://man.archlinux.org/man/arch-audit.1.en) · [Arch Security Tracker](https://security.archlinux.org/all.json) · [Arch news feed](https://archlinux.org/feeds/news/)

## Updates on Android

Pull down on the overview to check for updates. The Packages card previews three entries and opens a searchable list of the available package and version changes. Update system continues to authorize a full Arch upgrade. The review card opens announcement details and links to the complete official article. Check the packages and versions in the article to determine whether its instructions apply to this server.

While an upgrade runs, the overview shows its reported stage and elapsed time. The current worker reports stages and prompts without a measurable overall percentage, so the progress bar remains indeterminate. Expand details for recent output. Open Last update for the recorded result, start and finish times, last reported stage, exit status, and bounded logs. Reconnection restores the job from its server record. A restart recommendation opens the existing power controls for explicit authorization.

## Installer preparation

The Nexora installer offers System Updates setup after SSH configuration. For an existing installation, run the standalone installer stage as root with `deploy/updates/install.sh <paired-linux-account>`. An administrator approves enrolling the named non-root account and keeping its user manager active after logout. When dependencies are missing, the installer prompts before any full interactive package upgrade. It checks `pacman-contrib`, `fakeroot`, `tmux`, Python, sudo, polkit, and optional `arch-audit`. The enrolled account still needs its existing sudo authorization for pacman.

The stage installs the root-owned SSH entry point, the background worker and its systemd template, and creates the runtime locks and job directories through systemd-tmpfiles. A fresh SSH login picks up membership in the `nexora-update` group. Existing Linux sudo policy authorizes the fixed operations. The Go service remains unprivileged. The former tmux setup is retained for older paired Android versions.

### Existing servers

Install the matching backend and both checker units together. The standalone Updates stage installs the units and the SSH runner. The normal full installer builds the matching backend after setting up the units. On a server with System Backup installed, run `sudo bash deploy/backup/repair.sh <paired-linux-account>` from the same checkout to install its snapshot verification commands. Both checker units are wanted by nexora.service. The checker starts with an empty cache the first time and keeps its own database independent of earlier in-process checks.

Check the following after deployment.

```sh
systemctl is-active nexora.service nexora-update-checker.socket nexora-update-checker.service
systemctl show nexora.service -p RestrictNetworkInterfaces
systemctl show nexora-update-checker.service -p DynamicUser -p NoNewPrivileges
journalctl -u nexora-update-checker.service -n 20 --no-pager
```

A pre-existing checkupdates link with repeated slashes in the local database path is supported. An unrelated link is rejected and reported in the checker journal. The HTTPS service should still allow only loopback and the configured NetBird interface. Open System Updates and refresh to check the time, package count and advisory status. The check does not perform an upgrade.

## Starting and recovering an upgrade

After reviewing notices, the administrator confirms the full upgrade in Updates. The app saves an operation ID before requesting `background-submit`. A dedicated pinned SSH session sends the password only in response to its exact sudo prompt. The root-owned helper admits the operation once and starts `nexora-upgrade@<id>.service`. The unit runs the full interactive `pacman -Syu` under a shutdown inhibitor and keeps the operation alive when the phone or SSH session disconnects. It uses the host package signature policy and does not auto-answer prompts.

The server holds a shared job lock and shutdown inhibitor while the upgrade runs. The existing Nexora power guard checks the package database lock, update locks, and logind state. Resolve an external package operation or stale pacman lock through normal Arch administration.

Root-owned records in `/var/lib/nexora-update-jobs` persist job IDs, stages, times, bounded package-manager output and the actual exit status. The helper uses read-only progress records in `/var/lib/nexora-update-progress` and scopes replies to the paired Linux account. Open Updates after reconnecting to recover the operation and any pending pacman prompt. The authorized response must match that job and the current prompt ID. Jobs interrupted by a server reboot or a stopped unit are reported as interrupted. A restart recommendation requires evidence that modules for the running kernel disappeared after the upgrade.

The System Backup helper detects a configured Btrfs root and verifies a read-only pre-snapshot before running pacman. It verifies the paired post-snapshot after a successful upgrade. Both snapshots are tagged with the operation ID and verified by number. A failed pre-snapshot stops the job. A post-snapshot failure is reported alongside the successful package transaction. See the [Snapper manual](https://man.archlinux.org/man/snapper.8.en).

## Verification

The Android start action requires verified package and runner state. When connection verification is lost, Nexora's protected recovery screen labels the known active job as stale. Restoring verified access refreshes the server's job record. Notifications use that recorded state and can be delivered on reconnection, subject to the app and Android notification settings.

Local fixtures exercise duplicate admission, boot reconciliation, state file safety, and manual prompt handling using a simulated child process. An Arch test deployment is required to verify systemd enrollment and persistence, real pacman and sudo behavior, package and security source results, and Snapper on Btrfs. Obtain administrator approval before running a real system upgrade.
