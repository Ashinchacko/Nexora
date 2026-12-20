# Nexora

Nexora is an Android home server manager for Arch Linux. The Go service provides secure pairing, administrator sign-in and CPU, RAM, swap, per-interface network and read-only storage monitoring over NetBird. Metrics history starts when the backend starts and covers up to 24 hours in memory. The Android app opens the existing dashboard after sign-in and labels its simulated data and controls.

## Server setup

Run the wizard from a complete Nexora checkout on a booted Arch Linux server. Use a regular account with sudo access. Keep an independent LAN SSH session or local console available while applying firewall changes.

You need Bash and Internet access. The wizard installs missing curl, jq and util-linux packages with pacman. The wizard offers to install OpenSSL, qrencode, Go, and nftables when missing using the existing Arch package database. Go 1.25 or later is required by the backend module. The installer requires a native NetBird daemon with a kernel network interface and an IPv4 address in `100.64.0.0/10`.

```sh
bash install.sh
```

Set `NEXORA_SSH_DOC_URL` to supply a link for the SSH setup instructions. The installer confirms before starting, uses NetBird’s own browser authentication, and reuses an existing connection. It reports the verified address, FQDN, and session expiration when NetBird provides them. You can check the connection with `sudo netbird status` or inspect its fields with `sudo netbird status --json`. [NetBird installation guide](https://docs.netbird.io/get-started/install)

### Optional Cloud Management API

The wizard explains how to create a dedicated service user with an Admin access token. Paste the token into its hidden prompt. It checks read access to groups and verifies the server peer against the NetBird IP and FQDN. A successful read does not establish write permissions. The wizard asks separately before disabling periodic login expiration for the verified server peer and confirms the result with a read back. [NetBird service-user and token guide](https://docs.netbird.io/manage/public-api)

If you approve persistence, the validated token is written atomically to `/etc/nexora/credentials/netbird-api-token`. The credential directory is root-owned with mode `0700` and the file has mode `0600`. The Nexora HTTPS service cannot read it. A future local token replacement workflow and expiration notifications can build on that credential path.

Rerun the wizard to check a partially completed setup or replace a token after it has been validated. It leaves existing connectivity in place and asks before writing credentials or changing the peer. Stage 1 does not configure sshd, NetBird policies, or enroll other devices.

### Discover and optional Podman setup

**Apps → Discover** lists Immich. Setup checks the connected server and lets you choose separate photo, database and backup destinations, a timezone and CPU machine learning. Installation runs as the paired rootless Podman owner and continues when Nexora closes. Discover shows the actual deployment status when you return. Existing browser shortcuts are preserved under **Registered links**.

The Arch wizard offers the optional Discover worker, the required Podman Compose packages and systemd user lingering with approval. An existing private and trusted NetBird HTTPS proxy is required for **Open Immich**. Serve the initial Immich account registration to authorized administrator devices only. [Immich setup and recovery](docs/immich.md)

The separate optional Podman broker reports containers, services, images, volumes and networks. It preserves existing authorized contexts and operations. The Immich deployment is grouped under its rootless user service and must be updated as a coordinated release. [Podman setup and supported updates](docs/podman.md)

### Optional Btrfs storage

After the API step, press Enter to skip storage without inspecting disks or changing mounts or fstab. Opting in installs missing Python, btrfs-progs and util-linux tools with pacman. Use a trusted checkout. Back up all data separately and keep devices connected and idle throughout setup.

Choose RAID 1 for two copies across at least two drives, or RAID 10 for striping and mirroring across at least four. Choose each drive explicitly. Review the serials, signatures, capacity estimate and exact paths before typing the displayed confirmation. **Formatting destroys data. RAID is not a backup.** An unresolved system disk stops setup. Mounted drives, active dependencies and ambiguous identities are ineligible.

The wizard verifies both profiles, creates `General_Storage` and mounts its `main_pool` subvolume at `/Storage/main`. It saves the original table as `/etc/fstab.nexora-backup-*`, verifies the proposed UUID entry and checks the mount after installation. A verified existing pool can be kept unchanged.

If interrupted, keep all members connected. Skip storage to continue the rest of installation. Review `/var/lib/nexora-storage/pending.json`, `lsblk -f`, `findmnt --mountpoint /Storage/main` and `findmnt --verify` before manual recovery. Preserve the filesystem and compare any fstab backup with the current file before restoring changes. Never repeat formatting to repair a failed mount. Clear the pending record only after resolving the recorded attempt.

### Local TLS and terminal pairing

Stage 2 follows the manually validated OpenSSL flow. It generates one P-256 CA per installation for 1,825 days with `openssl req -new -x509`. It uses a separate P-256 server key, a request from `openssl req -new`, and `openssl x509 -req -CAcreateserial` to issue the 90-day server certificate. The certificate SAN contains the connected NetBird IPv4 address and the NetBird FQDN when available. A long FQDN still appears in the DNS SAN even when OpenSSL requires the shorter IP as the common name. Verification covers the TLS server purpose, trust chain, IP, optional DNS name, validity, and matching keys.

| Files | Location |
| --- | --- |
| Public CA, server certificate, and server private key | `/etc/nexora/tls/` |
| CA signing key and serial | `/var/lib/nexora/pki/` |

The wizard stages material privately and installs it after verification. Private keys use mode `0600`. The signing key stays under root-only access. Reruns reuse valid material for the current address. If existing files fail verification, restore the matching files before retrying. The wizard preserves the existing CA.

The installer displays the endpoints and the normalized SHA-256 fingerprint reported by `openssl x509 -noout -fingerprint -sha256` on the public CA certificate. The version 1 QR contains only the server HTTPS address on port `8443` and that CA fingerprint. It renders in the terminal with `qrencode -t ANSIUTF8 -m 4` and falls back to UTF8. Run `NEXORA_QR_FORMAT=UTF8 bash install.sh` to select that format directly. The address and fingerprint are also printed as text.

### Permanent deployment

The installer locates the running NetBird systemd service and interface. It inspects the current firewall and asks before adding the dedicated `inet nexora_api` nftables table. The rule drops traffic to the Nexora address and port from interfaces other than NetBird and loopback. The loopback exception is used for local HTTPS verification. The rules load before Nexora at boot. Existing firewall policies still govern allowed NetBird peers.

The Go service runs as the unprivileged `nexora` user, with read-only HTTPS credentials supplied by systemd. The binary is installed at `/usr/local/bin/nexora-server`, configuration is in `/etc/nexora/config.json`, and SQLite data is private to Nexora under `/var/lib/nexora-data/`. The installer explicitly asks to create the first administrator and reads the confirmed passphrase with terminal echo disabled. Use at least 15 characters. A rerun preserves the administrator and CA. The installer verifies the candidate before replacing the working binary and restores deployed files if activation fails.

After installation, connect the phone to the same NetBird network and open Nexora. Under **Connect Server**, scan the installer QR code or enter the printed address and CA fingerprint. A valid scan starts verification automatically. Sign in with the administrator created during installation. **Remember me** encrypts the session token using Android Keystore. Nexora verifies the saved connection on startup and offers **Retry** if the server is unreachable. **Settings → Account & server connection** shows verified server details and lets you reconnect, sign out, change servers, or forget the pairing. Remaining simulated dashboard controls are labeled as previews.

The service retries its configured NetBird address after interface loss. If NetBird assigns a different address or interface, consult the server configuration, firewall rule, and certificate from LAN SSH or the console before deploying with the new address. Scheduled certificate renewal is deferred.

```sh
systemctl status nexora.service nexora-firewall.service
journalctl -u nexora.service
sudo nft list table inet nexora_api
```

The local installer check verifies the service's listener, trusted health endpoint, and loaded firewall rule. To verify network reachability, run the health request from a permitted NetBird peer and confirm that access to the same address and port from a routed non-NetBird interface fails. If another firewall manager reloads the whole ruleset, verify the Nexora table and reload the Nexora firewall service from the recovery connection. See the [pairing and API contract](docs/backend-api.md).

## Arch System Updates

The installer offers System Updates setup for the paired SSH account. It checks package dependencies and asks before enrolling the account for a persistent systemd user manager. The Android **Updates** screen checks Arch packages over the existing administrator HTTPS connection. After confirmation it opens an interactive SSH upgrade that continues on the server if the phone disconnects. The upgrade result is available from the same Updates screen after reconnecting. [Setup, recovery, and operating limits](docs/system-updates.md)

## Installer checks

The optional SSH setup enables the native Terminal and Files over NetBird. Use the guides to generate a device key before pairing, authorize the phone on Arch, verify the SSH host fingerprint, and unlock the SFTP browser with your Android screen lock. [SSH setup and key management](docs/ssh-setup.md) · [Native Files setup](docs/file-management.md#native-sftp-on-android)

```sh
bash -n install.sh
bash tests/install-storage-test.sh
python3 -B -m unittest discover -s tests -p 'test_storage*.py'
bash tests/storage-images.sh  # requires btrfs-progs, uses only fresh sparse images
bash -n deploy/install-backend.sh
bash -n deploy/updates/install.sh
bash tests/updates/installer-stage.sh
python3 -B tests/updates/job-state.py
shellcheck install.sh deploy/install-backend.sh tests/install-test.sh tests/install-tls-test.sh
bash tests/install-test.sh
bash tests/install-tls-test.sh
(cd server && go test ./... && go vet ./...)
```

The fixtures use simulated NetBird and Management API responses. TLS checks run the real OpenSSL and qrencode in temporary directories. See the [handoff](NEXORA_CONTEXT.md) for verification status.

## Read-only storage and optional SMART summaries

The server reads Linux disk, filesystem and MD statistics without granting Nexora raw device permissions. The Home picker and System → Storage use the same inventory. Unmounted disks can show capacity with usage unavailable. Btrfs groups and Linux MD arrays are distinct.

SMART is optional. The HTTPS service never runs smartctl. On systems with smartmontools and the nexora group, an administrator can build the separate collector from the server directory using `go build -o nexora-smart ./cmd/nexora-smart`. If desired, install the reviewed binary as root-owned and run it locally with no arguments on a ten-minute schedule. Do not give the service account sudo access. The collector checks eligible whole disks, requests standby protection on ATA/SCSI drives, skips inactive NVMe controllers and publishes only short-lived summaries in /run/nexora-smart. Some USB bridges cannot report power state or SMART safely. Missing support leaves health unavailable. No helper or schedule is installed automatically.
