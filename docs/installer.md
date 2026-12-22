# Nexora installer operations

Run the wizard from a trusted complete checkout on a booted Arch Linux host. The core needs an x86-64 or AArch64 Linux kernel, systemd, sudo or a root console, space for a local Go build, and a native NetBird session with a kernel interface. The wizard detects the system filesystem, mounted Btrfs subvolumes, free space, CPU, memory and available interfaces. Btrfs enables optional storage and backup integrations. Their own verification may reject particular subvolume layouts. The main wizard never provisions a pool or changes existing RAID, partitioning or fstab.

## Packages and optional features

The core installer checks Bash, coreutils, util-linux, iproute2, curl, jq, OpenSSL, qrencode, nftables, systemd and the Go version required by `server/go.mod`. It builds under an ordinary account and starts the API and monitoring collector as the locked `nexora` service account. Missing packages are requested from the existing Arch database. If the cached transaction fails, updating package lists requires approval for a full Arch upgrade. Verify package prompts and resolve failed full upgrades before retrying. [Arch maintenance guidance](https://wiki.archlinux.org/title/System_maintenance#Partial_upgrades_are_unsupported)

| Feature | Additional requirements |
| --- | --- |
| NetBird connection | Existing native daemon or the official NetBird Linux installer and browser sign-in |
| Drive health and temperature | smartmontools, device support, Python and optional Btrfs tools for Drive Protection |
| SSH and Files | OpenSSH, Python, ACL tools, an enrolled ordinary Linux account and device key |
| Storage management | Btrfs tools, Python, systemd and the explicitly paired account |
| System Backup | Supported mounted Btrfs root, Snapper, Python and separate enrollment for SSH operations |
| System Updates | pacman-contrib, fakeroot, optional arch-audit, Python and the existing SSH worker dependencies |
| Discover apps | Rootless Podman, podman-compose, YAML, time-zone data and a persistent user manager |
| Application HTTPS | Caddy, OpenSSL, Python and private NetBird access |

Separate enrollment and runtime dependencies remain in the existing helper installers. Enable optional features during initial setup or later using their feature guides. [Storage](storage-provisioning.md) · [System Backup](system-backup.md) · [System Updates](system-updates.md) · [Immich](immich.md) · [Certificates](certificates.md)

## NetBird and pairing

Allow administrator phone peers to reach TCP 8443 on the server in NetBird. Review any broader rule such as NetBird's default full-mesh policy before relying on a restricted policy. The wizard reuses existing groups and policies. Its optional Cloud API step can update login expiry only on the verified server peer with consent. No NetBird API token is needed for ordinary pairing. [NetBird access policies](https://docs.netbird.io/manage/access-control/manage-network-access)

The QR contains the verified NetBird HTTPS URL, public CA fingerprint and optional SSH connection metadata. The final screen can show the same values for manual pairing. No administrator password, setup key, API token or private key is included.

## Update, repair and remove

Update installs the version in the current checkout. Repair runs the same checked deployment against that checkout and works after a partially completed install. The wizard preserves the configuration, valid TLS identity, administrator, monitoring history and workloads. Go and applicable units are staged and the backend attempts rollback if local verification fails. Repair requires the existing NetBird address and interface. If they changed, restore the expected connectivity or have an administrator review the saved settings and firewall before publishing a new endpoint.

Uninstall removes the core API and monitoring services and the dedicated Nexora API firewall table. It leaves the administrator database, history, certificates, configuration, optional helpers, NetBird, installed applications and user files. To restore the core, rerun the wizard and choose Repair. Application removal and data deletion require their existing separate tools.

## Diagnose a failed run

The wizard prints a private log path. The log contains stage, compatibility and fixed failure information. Browser sign-in, credential-bearing commands and raw output that may include credentials are kept out of that file. For service startup, review the local journals from the server console.

```sh
systemctl status nexora.service nexora-monitor.service nexora-firewall.service
journalctl -u nexora.service -u nexora-monitor.service -b
sudo netbird status
sudo nft list table inet nexora_api
```

Local success requires the API and monitor to run and be enabled for boot, the trusted HTTPS endpoint and expected listener, the firewall restriction and a fresh monitoring sample. For a newly provisioned administrator it also checks a real login and authenticated storage inventory and revokes the verification session. Existing credentials remain in place and can be tested by signing in from the phone. NetBird connectivity from the phone, optional hardware or application availability and reboot behavior require testing on the actual installation.
