# Nexora installer operations

Run `bash install.sh` from a trusted complete checkout on a booted Arch Linux x86-64 or AArch64 server. Use an existing local Linux administrator with sudo access, a local home directory and subordinate UID/GID ranges for rootless Podman. Keep a local console or LAN SSH session available during setup.

The wizard installs one complete server. It checks hardware, available space, network interfaces, root filesystem and mounted Btrfs layouts. It installs the current checkout, enrolls its supporting services and verifies them before showing a pairing QR code. The installer leaves existing disks, partitions, arrays and mount configuration in place.

## Connecting your phone

1. Sign in to NetBird if prompted. Allow only your administrator devices to reach Nexora HTTPS and SSH on the server. Existing NetBird policies stay in force.
2. For the first SSH enrollment, generate a device key in the Android app's **SSH key setup**. Enter your phone's NetBird address and paste its **public** key into the wizard. A fresh server gets a key-only OpenSSH listener on the NetBird address. If OpenSSH already runs, the wizard checks its existing key and SFTP settings.
3. Scan Nexora's final QR code and sign in with the administrator account created by setup. The QR includes the public CA and SSH host fingerprints. You can also display the manual pairing values.

The Linux account runs the rootless containers and SSH helpers. It is separate from the Nexora administrator account. The Go API and monitoring collector run under the locked Nexora service account. The wizard retains a root-only SSH enrollment record so Update and Repair can verify the saved device and SSH host key without asking for the key again. Existing installations without that record enroll the phone once. The record and QR contain no private keys, passwords or API tokens.

## Packages and hardware

The wizard checks Arch packages for Go, OpenSSH, rootless Podman and Compose, Caddy, Btrfs, Snapper, SMART, ACLs, System Updates and supporting tools. A transaction using the existing package database must add missing packages without upgrading installed dependencies. If that transaction needs upgrades or cannot complete from the current package database, refreshing it requires approval for a full Arch upgrade. [Arch maintenance guidance](https://wiki.archlinux.org/title/System_maintenance#Partial_upgrades_are_unsupported)

Storage and drive-health services remain installed when there are no eligible drives. System snapshots require a writable, dedicated Btrfs root subvolume with a compatible Snapper layout. An unsupported root still gets the backup tools and status service. Nexora preserves existing snapshot retention and replication destinations. Choose a destination explicitly before enabling replication to another filesystem. Automatic drive-protection shutdown stays governed by the saved Drive Protection policy. If the configured repositories lack `arch-audit`, System Updates reports security advisory data as unavailable.

## Update, repair and remove

- **Update Nexora** installs the version in the current checkout, including helper scripts and catalogs.
- **Repair installation** runs the same checked deployment and resumes setup if it stopped before a required component was ready. Keep the same NetBird address, trust identity and Linux account.
- **Add phone SSH key** refreshes the SSH utility and authorizes a phone with a NetBird-address-restricted key. Run `bash install.sh --ssh-add-key` to open this action directly. [Phone key registration](ssh-setup.md#register-another-phone-through-the-installer)
- **View installation status** lists the main service and helper states.
- **Uninstall Nexora** removes the core API, monitoring services and their dedicated firewall rules. It keeps applications, user data, certificates, administrator accounts, history, NetBird and SSH.

An incompatible account, actively locked worker, changed key or conflicting existing layout stops the affected stage with a diagnostic. Correct the condition and rerun setup. The core worker validates and rolls back its staged service files on failure. Supporting components completed before a later failure remain available for the next run.

## Verification and diagnostics

Setup checks verified HTTPS, the administrator access boundary, a fresh monitoring sample, the SSH host and device authorization, rootless Compose, storage inventory, drive monitoring, backup reports, application certificates and service boot settings. Fresh installations also validate an administrator login and authenticated storage response. Test an existing administrator login from the phone after pairing.

The wizard prints a private log path. Package diagnostics and service setup details go there. NetBird browser sign-in and account credentials stay out of the log. If a service fails, use its local systemd journal for more detail.

```sh
systemctl status nexora.service nexora-monitor.service nexora-firewall.service
journalctl -u nexora.service -u nexora-monitor.service -b
sudo netbird status
```
