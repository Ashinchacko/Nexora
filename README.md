# Nexora

Nexora is an Android home server manager for Arch Linux. The Go service provides secure pairing, administrator sign-in and CPU, RAM, swap, per-interface network and read-only storage monitoring over NetBird. The server records monitoring history independently of the Android app. The Android app opens the existing dashboard after sign-in and labels its simulated data and controls.

## Server setup

1. Open a terminal on your booted Arch Linux server, or connect over LAN SSH, using an account with sudo access.
2. From a complete Nexora checkout, run:

   ```sh
   bash install.sh
   ```

3. Follow the wizard to connect NetBird, create the Nexora administrator and enroll your Android SSH public key. Scan the final QR code in Nexora and sign in.

The wizard installs the complete server and verifies its services. Rerun it to update, repair, check status or remove the core backend. [Installer requirements and troubleshooting](docs/installer.md)

**Update Nexora** and **Repair installation** refresh the backend and its supporting helpers, including Discover. On the phone, open **Apps → Discover** to manage Immich, or **Apps → Updates** to review a compatible official release. [Application recovery and updates](docs/immich.md)

## Arch System Updates

The installer sets up System Updates for the paired Linux account and verifies the persistent user manager. The Android **Updates** screen checks Arch packages over the existing administrator HTTPS connection. After confirmation it opens an interactive SSH upgrade that continues on the server if the phone disconnects. The upgrade result is available from the same Updates screen after reconnecting. [Setup, recovery, and operating limits](docs/system-updates.md)

## Installer checks

The wizard enrolls SSH for Terminal and Files over NetBird. Use the guides to generate a device key before pairing, authorize the phone on Arch, verify the SSH host fingerprint, and unlock the SFTP browser with your Android screen lock. [SSH setup and key management](docs/ssh-setup.md) · [Native Files setup](docs/file-management.md#native-sftp-on-android)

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

## Storage and SMART monitoring

The server reads Linux disk, filesystem and MD statistics without granting Nexora raw device permissions. The Home picker and System → Storage use the same inventory. Unmounted disks can show capacity with usage unavailable. Btrfs groups and Linux MD arrays are distinct.

The wizard installs a separate root-owned SMART collector on a ten-minute timer. The HTTPS service reads its short-lived reports without disk access or sudo. The collector checks eligible whole disks, requests standby protection on ATA/SCSI drives and skips inactive NVMe controllers. Unsupported drives and USB bridges can report health as unavailable.

## Administrators and notifications

Run `bash install.sh` on the server and choose **Add administrator** to show a short-lived invitation QR. On the new phone, connect to the authorized NetBird network, scan the QR in Nexora, and choose an independent password. **Manage administrators** revokes pending invitations or account access. Android **Administration** lists active and pending accounts and their registered Nexora devices.

Open the bell for server notification history. Under **Settings → Notification Settings**, choose which alerts appear on this device. Enable **Keep me signed in** to let Android check notifications periodically when the app is closed. Notifications can arrive late while Android defers background work or NetBird is disconnected. [API and access boundaries](docs/backend-api.md)
