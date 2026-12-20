# Add storage to an existing Nexora server

The paired Android Storage screen supports initializing one physical drive or creating a new Btrfs RAID 1 or RAID 10. The helper is installed once on the Arch server through the standalone `deploy/storage-provision/install.sh` setup, with the local Linux username already paired for native SSH. Run it interactively with sudo from a trusted Nexora checkout. Reconnect after enrollment. The setup uses the host's existing Btrfs and systemd tools and has no Go privilege or sudo-policy changes.

```sh
sudo bash deploy/storage-provision/install.sh YOUR_PAIRED_LINUX_USER
```

In **System → Storage**, use **Initialize drive** under **Physical Drives**, or **Create RAID** under **RAID Arrays**. Single-drive Btrfs uses single data and DUP metadata. Its metadata copies are on the same drive. RAID 1 needs at least two physical drives. Nexora requires at least four and an even count for RAID 10. The wizard shows an estimate based on the selected capacities and profiles. The result shows measured filesystem capacity. [Btrfs format and profiles](https://btrfs.readthedocs.io/en/latest/mkfs.btrfs.html)

Choose the name, filesystem label, immediate mount directory under `/Storage`, subvolume name, storage purpose, and optional snapshot policy. The enrolled account gets private write access in the new mount's `data` directory. The mount root remains root-owned so the snapshot and mount guards can verify it. The empty underlying mount directory is restricted if the filesystem is absent. The purpose is recorded with the provisioning job and does not move data. Existing native Files can list the storage through the live mount inventory and use the `data` directory through SFTP.

Existing signatures and partitions appear before the final review. Selecting a drive with signatures requires separate acknowledgement. Review and type the exact storage name in Android, then use the server's administrator prompt in the dedicated SSH terminal. The terminal presents the actual device selection again. The helper checks hardware identity and usage at admission and before formatting. It refuses changed devices, active dependencies, system disks, existing arrays, registered Backup filesystems, protected signatures, and unresolved device ownership.

## Jobs and recovery

After acceptance, the systemd worker owns the operation separately from the SSH session. Returning to Storage shows the recorded job and completed stages. The worker creates a Btrfs filesystem and the selected subvolume, preserves a copy of fstab, validates a UUID-based entry, and verifies the live mount, filesystem, and account access. Review failed or interrupted operations before changing the selected devices. The helper retains the root-owned record in `/var/lib/nexora-storage-provision` and never automatically repeats formatting. Interrupted stages after formatting require administrator recovery.

Snapshot templates require the separately installed Backup Infrastructure. When enabled, provisioning creates a dedicated Snapper configuration, registers the job in **Server Backup**, verifies an initial restore point, and enables the selected schedule. Local snapshots cover the new subvolume. An independent backup repository still needs its own administrator-approved setup.

Mounted Btrfs arrays with matching RAID profiles under `/Storage` display the last scrub status, progress, result and reported device error counters. Start and cancel are separately authorized through SSH and sudo. A start runs independently of the phone and uses Btrfs scrub with repair disabled. The filesystem must remain mounted while scrubbing. [Btrfs scrub behavior](https://btrfs.readthedocs.io/en/latest/btrfs-scrub.html)

## Delete a Btrfs RAID array

In **System → Storage → RAID Arrays**, open an array’s menu and choose **Delete RAID array** to request a fresh review. The review shows the mounted filesystem, UUID, capacity, member devices, local snapshots and known dependencies. Eligibility requires a supported whole-drive Btrfs RAID 1 or RAID 10 mounted directly under `/Storage` with all members present. Stop or move the listed consumers and resolve any backup repository, custom mount configuration or active maintenance before proceeding. Review blockers are displayed even when the server cannot issue an authorization fingerprint.

Type the exact array name and acknowledge data loss in Android. Enter the name again after interactive sudo in the existing SSH terminal. The worker validates the fresh proof and jobs under the shared locks. It records recovery copies of the mount and local backup configuration, retires the reviewed schedules and mount entries, and removes the Btrfs signatures from the verified members. Mounts are unmounted normally, and the member operation uses an exclusive lock without a force option. Physical sanitization is a separate operation. [Filesystem signature removal](https://github.com/util-linux/util-linux/blob/master/misc-utils/wipefs.8.adoc) · [Btrfs device handling](https://btrfs.readthedocs.io/en/latest/btrfs-device.html)

The accepted job survives SSH disconnects. Storage shows its completed stages and separately lists drives whose signatures were verified clear. A partial or interrupted job requires administrator review of its saved records and the affected drives. Restoring mount configuration alone cannot recover removed signatures or restore data. The one-time job is never replayed.

Non-destructive import of existing formatted drives and storage-purpose integration with the application and backup pickers are pending. The standalone helper supports immediate children of `/Storage` with required boot mounts. Newly created volumes are available through the live Files mount inventory and the recorded writable path.
