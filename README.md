# Nexora

Nexora is an Android home server manager for Arch Linux. The Go service provides secure pairing, administrator sign-in and CPU, RAM, swap, per-interface network and read-only storage monitoring over NetBird. The server records monitoring history independently of the Android app. The Android app opens the existing dashboard after sign-in and labels its simulated data and controls.

## Server setup

1. Open a terminal on your booted Arch Linux server, or connect over LAN SSH, using an account with sudo access.
2. From a complete Nexora checkout, run:

   ```sh
   bash install.sh
   ```

3. Follow the prompts to connect NetBird and create the first Nexora administrator. Connect your phone to the same authorized NetBird network, open Nexora, scan the QR code and sign in.

The wizard preserves existing drives, RAID, applications and data. Rerun it to update, repair, check, or remove the core backend. [Installer requirements, optional features, and troubleshooting](docs/installer.md)

**Update Nexora** and **Repair installation** also refresh the helper for enrolled Discover installations. On the phone, open **Apps → Discover** to manage Immich, or **Apps → Updates** to review a compatible official release. [Application recovery and updates](docs/immich.md)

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
