# Drive Protection

The optional Drive Protection stage installs the existing SMART collector and two host timers. Monitoring starts automatically and runs without a paired phone. Automatic shutdown starts off on a new installation. It can be enabled during setup or in **System → Storage → Drive Protection**. Android controls require the paired administrator's native SSH connection and interactive sudo. The Go service reads an authenticated, read-only status report.

## Upgrade an existing server

Run these commands from the trusted Nexora checkout on Arch. The main installer can provision the same stage. Use the normal backend upgrade to expose the matching authenticated report endpoint.

~~~sh
sudo pacman -S --needed smartmontools btrfs-progs python
build_dir=$(mktemp -d)
(cd server && CGO_ENABLED=0 go build -mod=readonly -trimpath -o "$build_dir/nexora-smart" ./cmd/nexora-smart)
sudo bash deploy/hardware/install-smart.sh "$build_dir/nexora-smart"
sudo bash deploy/drive-protection/install.sh
rm -- "$build_dir/nexora-smart"
rmdir -- "$build_dir"
~~~

Check the timers and their most recent records.

~~~sh
systemctl status nexora-smart.timer nexora-drive-protection.timer nexora-drive-protection-shutdown.timer
journalctl -u nexora-drive-protection.service -u nexora-drive-protection-shutdown.service
~~~

The collectors use fixed smartctl reads and the existing no-wake checks for standby SATA and inactive NVMe devices. They read previous self-test results when supported. Btrfs counters come from mounted filesystems and are never reset. See the [Arch smartctl manual](https://man.archlinux.org/man/smartctl.8) and [Btrfs device statistics](https://btrfs.readthedocs.io/en/latest/btrfs-device.html).

## What the alerts mean

- **Low risk** records early signals such as an isolated reallocation or interface error.
- **Medium risk** records recurring errors, missing drives, self-test failure, or device-reported endurance and spare-capacity warnings. Interface errors can indicate a cable or connection problem.
- **High risk** requires confirmed device evidence, such as failing ATA SMART health, a critical NVMe reliability or read-only warning, or repeated increases in measured uncorrectable media errors.
- **Health unknown** includes unavailable, unsupported, sleeping, stale, or unverifiable identity. Unknown readings never initiate shutdown.

A verified high-risk incident can schedule a two-minute countdown after a five-minute startup grace period when automatic shutdown is enabled. The service records alerts before dispatch and exposes them to the paired Android inbox during the next authenticated sync. Journal records and the server incident history remain available even if a phone was disconnected. The service cannot confirm phone delivery.

**Ignore warning** acknowledges the exact incident and cancels any pending countdown that has not been dispatched. Acknowledgement survives reboots. Restoring protection clears the acknowledgement and permits a fresh countdown for an incident without a previous dispatch attempt. A consumed attempt does not repeat after reboot. A replacement drive has its own identity.

The shutdown worker checks the active upgrade, deployment, storage and backup locks and systemd inhibitors. A failure to verify maintenance state defers dispatch. An eligible request uses ordinary systemd poweroff with explicit [inhibitor checking](https://man.archlinux.org/man/core/systemd/systemctl.1). The worker records the attempt before invoking systemd. It does not retry an unconfirmed request.

Root keeps private reports under /run/nexora-smart/evidence and persistent incident records under /var/lib/nexora-drive-protection. The Go service can read only the sanitized report under /run/nexora-drive-protection. The HTTPS service user cannot change settings, submit evidence, or request protective shutdown through this feature.
