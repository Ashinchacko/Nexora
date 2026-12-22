# Add storage to an existing Nexora server

The paired Android Storage screen supports initializing one physical drive or creating a new Btrfs RAID 0, RAID 1, or RAID 10. The helper is installed once on the Arch server through the standalone `deploy/storage-provision/install.sh` setup, with the local Linux username already paired for native SSH. Run it interactively with sudo from a trusted Nexora checkout. Reconnect after enrollment. The setup uses the host's existing Btrfs and systemd tools and has no Go privilege or sudo-policy changes.

```sh
sudo bash deploy/storage-provision/install.sh YOUR_PAIRED_LINUX_USER
```

In **System → Storage**, use **Initialize drive** under **Physical Drives**, or **Create RAID** under **RAID Arrays**. Single-drive Btrfs uses single data and DUP metadata. Its metadata copies are on the same drive. Nexora supports one or more physical drives for RAID 0, two or more for RAID 1, and three or more for RAID 10. RAID 0 uses the same profile for data and metadata and has no redundancy. A single drive failure can destroy the array. For multi-drive arrays, drives of the same capacity are recommended. One-drive RAID 0 and three-drive RAID 10 require an allocator and kernel that support those layouts. The wizard shows an estimate based on the selected capacities and profiles. The result shows measured filesystem capacity. [Btrfs format and profiles](https://btrfs.readthedocs.io/en/latest/mkfs.btrfs.html)

For RAID, select drives, choose the profile, name the storage, and review. For a standalone disk, open an eligible physical drive, name the storage, and review. Nexora derives the filesystem label and an immediate mount directory from the name. For example, `Media_Storage` mounts at `/Storage/Media_Storage`. The server generates the internal subvolume, checks for mount, label, and fstab conflicts, and writes a UUID-based mount entry.

A successful RAID deletion releases its name and mount reservation. RAID creation and standalone initialization check current mounts, filesystem labels and startup entries under the existing storage lock. Completed jobs remain in Logs, including older jobs that have no matching filesystem UUID, and their recorded paths identify mount directories that can be checked for reuse. Reuse requires the exact path and an empty, unmounted directory owned by root with safe permissions. Current data, startup entries, active mounts and pending or incomplete operations still block reuse.

On an existing server, rerun the standalone setup command above with the same enrolled SSH account to update the helper and refresh its inventory. Existing job records are retained. The next report replaces name conflicts cached by the older helper. A Go backend restart is unnecessary for the helper upgrade.

The enrolled SSH account shown in the review manages the new mount's private `data` directory. The worker checks that the account can create directories and files, rename and move files, and delete its test files. The mount root remains root-owned, and the underlying empty directory is restricted while the filesystem is absent. Files discovers the new mount through the existing live inventory.

The final review shows exact devices and existing signatures. Acknowledge the data loss and type the exact storage name. Enter the Linux sudo password in the Storage authorization dialog. The server admits only the reviewed operation, checks hardware identity and usage again before formatting, and rejects protected, active, ambiguous or backup-referenced storage.

## Jobs and recovery

After acceptance, the systemd worker owns the operation separately from the SSH session. Returning to Storage shows the recorded job and completed stages. The worker creates a Btrfs filesystem and the selected subvolume, preserves a copy of fstab, validates a UUID-based entry, and verifies the live mount, filesystem, and account access. Review failed or interrupted operations before changing the selected devices. The helper retains the root-owned record in `/var/lib/nexora-storage-provision` and never automatically repeats formatting. Interrupted stages after formatting require administrator recovery.

Mounted Btrfs arrays with matching RAID profiles under `/Storage` display the last scrub status, progress, result and reported device error counters. Start and cancel are separately authorized through SSH and sudo. A start runs independently of the phone and uses Btrfs scrub with repair disabled. The filesystem must remain mounted while scrubbing. [Btrfs scrub behavior](https://btrfs.readthedocs.io/en/latest/btrfs-scrub.html)

## Remove standalone storage

Open **System → Storage → Physical Drives** and choose **Remove standalone storage** from the drive menu or details. Review the mount, drive identity, and dependencies. Type the exact storage name and authorize with sudo. The persistent job backs up fstab, unmounts the reviewed storage normally, and removes only its matching UUID-based startup mount entries.

This works for supported whole-drive standalone Btrfs volumes mounted directly under `/Storage`. Active consumers, backup and Snapper configurations, and custom or ambiguous mounts must be resolved before admission. Removal preserves the filesystem, its files and snapshots, and the mount directory. The old label still conflicts while that filesystem exists. After reclaiming the disk through the separate **Wipe drive** action, the name and verified empty mount directory can be reused.

## Wipe an unused physical drive

Under **Physical Drives**, choose **Wipe drive** for an eligible drive with existing signatures. Review the device path, serial number, and detected signatures. Type the exact device path and authorize using the existing sudo dialog. The persistent job clears filesystem signatures on the reviewed partitions before clearing the whole-drive signatures and partition table. Wipe completes without creating a replacement filesystem or mount.

The operation makes existing files inaccessible and clears only signatures. It does not overwrite the full drive for secure disposal. Mounted drives, protected partitions, registered backup disks and existing RAID members remain blocked. If a wipe stops after the first write, the drive stays reserved for administrator review. [wipefs manual](https://man.archlinux.org/man/wipefs.8.en)

## Delete a Btrfs RAID array

In **System → Storage → RAID Arrays**, open an array’s menu and choose **Delete RAID array** to request a fresh review. The review shows the mounted filesystem, UUID, capacity, member devices, local snapshots and known dependencies. Eligibility requires a supported whole-drive Btrfs RAID 0, RAID 1, or RAID 10 mounted directly under `/Storage` with matching data and metadata profiles and all members present, including supported one-drive RAID 0 and odd-count RAID 10 arrays. Stop or move the listed consumers and resolve any backup repository, custom mount configuration or active maintenance before proceeding. Review blockers are displayed even when the server cannot issue an authorization fingerprint.

Type the exact array name and acknowledge data loss in Android. Authorize with the Linux sudo dialog on the Storage screen. The request binds the exact-name confirmation to this array and review. The worker validates the fresh proof and jobs under the shared locks. It records recovery copies of the mount and local backup configuration, retires the reviewed schedules and mount entries, and removes the Btrfs signatures from the verified members. Mounts are unmounted normally, and the member operation uses an exclusive lock without a force option. Physical sanitization is a separate operation. [Filesystem signature removal](https://github.com/util-linux/util-linux/blob/master/misc-utils/wipefs.8.adoc) · [Btrfs device handling](https://btrfs.readthedocs.io/en/latest/btrfs-device.html)

The accepted job survives SSH disconnects. Home → Server tools → Logs → Storage operations shows its completed stages and lists drives whose signatures were verified clear. A partial or interrupted job requires administrator review of its saved records and the affected drives. Restoring mount configuration alone cannot recover removed signatures or restore data. The one-time job is never replayed.

Non-destructive import of existing formatted drives remains pending. The standalone helper supports immediate children of `/Storage` with required boot mounts. Newly created volumes are available through the live Files mount inventory and the recorded writable path.
