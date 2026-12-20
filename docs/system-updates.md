# Arch Linux System Updates

This feature uses the existing Nexora administrator session and NetBird pairing. Its read-only package checks run through the Go HTTPS API. Upgrade control and interactive input use the paired Linux account and Nexora's native SSH terminal.

## Package checks

The existing HTTPS backend stays on loopback and NetBird. Package checks run in `nexora-update-checker.service`, a separate unprivileged process using the same installed executable with `-mode update-checker`. Its dynamic Linux user has no capabilities, administrator database, pairing credentials or sudo rights. It needs outbound access to configured package mirrors, DNS, the Arch Security Tracker and Arch news. It does not listen on any IP port.

The checker uses a separate pacman database under its private systemd state directory. It reads the resolved configuration with `pacman-conf` and omits only `DownloadUser` in a temporary private copy. This prevents pacman from trying to change ownership to the host's alpm account inside the service sandbox. Downloads stay under the unprivileged checker identity. The host configuration, mirror list, signature requirements and SSH upgrade command stay unchanged. Only after a successful metadata sync through fakeroot does the checker run `checkupdates --nosync --nocolor` against that database. It writes the last result atomically to `/var/lib/nexora-update-checker/system-updates.json` and reloads it on restart. The API reads a bounded snapshot through `/run/nexora-update-checker.sock`, a systemd-owned Unix socket with mode 0600 for the nexora account. Each connection accepts one fixed byte, R for read or C for a refresh request. No package names, paths, URLs or commands are accepted. The existing authenticated GET and POST routes and phone UI stay unchanged. An unavailable checker returns HTTP 503. There is no direct internet fallback in the API.

Manual refresh has a 15-second cooldown. Failed checks retry after 30 minutes. A successful empty result is distinct from a failed check. The last successful package list and timestamp remain available after a failed refresh. Requests share one check. The service schedules checks about every six hours.

The package view uses Arch Security Tracker data through `arch-audit` and compares versions with `vercmp`. Security fixes are counted by package. Missing advisory data produces an unavailable status. Recent manual-intervention notices come from the official Arch news feed. Review relevant notices before confirming an upgrade. [checkupdates manual](https://man.archlinux.org/man/extra/pacman-contrib/checkupdates.8.en) · [arch-audit manual](https://man.archlinux.org/man/arch-audit.1.en) · [Arch news](https://archlinux.org/news/)

## Installer preparation

The Nexora installer offers System Updates setup after SSH configuration. For an existing installation, run the standalone installer stage as root with `deploy/updates/install.sh <paired-linux-account>`. An administrator approves enrolling the named non-root account and keeping its user manager active after logout. When dependencies are missing, the installer prompts before any full interactive package upgrade. It checks `pacman-contrib`, `fakeroot`, `tmux`, Python, sudo, polkit, and optional `arch-audit`. The enrolled account still needs its existing sudo authorization for pacman.

The stage installs the fixed SSH helper, creates the root-owned runtime lock files through systemd-tmpfiles, and enrolls the account in the `nexora-update` group. The polkit rule permits that group to hold a shutdown inhibitor. The Go service remains unprivileged. A fresh SSH login is required after enrollment. Verify that an already-running systemd user manager has picked up the group change before using the feature. [systemd logind configuration](https://www.freedesktop.org/software/systemd/man/262/logind.conf.html)

### Existing servers

Install the matching backend and both checker units together. The standalone stage installs the units and the SSH runner. It does not replace an older backend. The normal full installer builds the matching backend after setting up the units. Both units are wanted by nexora.service. The checker starts with an empty cache the first time and keeps its own database independent of earlier in-process checks.

Check the following after deployment.

```sh
systemctl is-active nexora.service nexora-update-checker.socket nexora-update-checker.service
systemctl show nexora.service -p RestrictNetworkInterfaces
systemctl show nexora-update-checker.service -p DynamicUser -p NoNewPrivileges
journalctl -u nexora-update-checker.service -n 20 --no-pager
```

A pre-existing checkupdates link with repeated slashes in the local database path is supported. An unrelated link is rejected and reported in the checker journal. The HTTPS service should still allow only loopback and the configured NetBird interface. Open System Updates and refresh to check the time, package count and advisory status. The check does not perform an upgrade.

## Starting and recovering an upgrade

The helper exposes the fixed SSH operations `status`, `start`, and `attach`. The administrator reviews notices and explicitly confirms before Android sends `start`. The helper verifies its prerequisites and starts a dedicated tmux job in the enrolled account's persistent systemd user manager. The worker runs `sudo pacman -Syu` and accepts responses to normal sudo and pacman prompts over the interactive SSH terminal. Detaching closes the Android terminal connection while the server job keeps its state. To resume, open Updates and attach to the current job.

The server holds a shared job lock and shutdown inhibitor while the upgrade runs. The existing Nexora power guard checks the package database lock, update locks, and logind state. Resolve an external package operation or stale pacman lock through normal Arch administration.

The SSH helper stores a bounded job history in `~/.local/state/nexora-system-updates/jobs.json`, in the enrolled account's private state directory. It records the job ID, Linux user, host, boot ID, tmux session, timestamps, and the actual process exit status when available. Missing terminal sessions with no recorded exit are surfaced as unknown. A changed boot ID interrupts a previously active job. Reboot recommendations require evidence that the running kernel's installed modules disappeared after a successful upgrade. Reviewed job metadata is available to the account after a reconnect. No sudo password or terminal transcript is stored by Nexora.

## Verification

The Android start action requires verified package and runner state. When connection verification is lost, Nexora's protected recovery screen labels the known active job as stale. Restoring verified access refreshes the server's job record. Notifications use that recorded state and can be delivered on reconnection, subject to the app and Android notification settings.

The Linux fixtures exercise duplicate admission, exit status, boot reconciliation, state file safety and real tmux detach with an isolated simulated worker. Actual pacman upgrades, logind persistence on Arch, physical Android recovery, and phone-to-server prompts still need verification in a disposable Arch environment.
