# Add storage to an existing Nexora server

The paired Android Storage screen supports initializing one physical drive or creating a new Btrfs RAID 0, RAID 1, or RAID 10. The helper is installed once on the Arch server through the standalone `deploy/storage-provision/install.sh` setup, with the local Linux username already paired for native SSH. Run it interactively with sudo from a trusted Nexora checkout. Reconnect after enrollment. The setup uses the host's existing Btrfs and systemd tools and has no Go privilege or sudo-policy changes.

```sh
sudo bash deploy/storage-provision/install.sh YOUR_PAIRED_LINUX_USER
```

In **System → Storage**, use **Initialize drive** under **Physical Drives**, or **Create RAID** under **RAID Arrays**. Single-drive Btrfs uses single data and DUP metadata. Its metadata copies are on the same drive. Nexora supports one or more physical drives for RAID 0, two or more for RAID 1, and three or more for RAID 10. RAID 0 uses the same profile for data and metadata and has no redundancy. A single drive failure can destroy the array. For multi-drive arrays, drives of the same capacity are recommended. One-drive RAID 0 and three-drive RAID 10 require an allocator and kernel that support those layouts. The wizard shows an estimate based on the selected capacities and profiles. The result shows measured filesystem capacity. [Btrfs format and profiles](https://btrfs.readthedocs.io/en/latest/mkfs.btrfs.html)

For RAID, select drives, choose the profile, name the storage, and review. For a standalone disk, open an eligible physical drive, name the storage, and review. Nexora derives the filesystem label and an immediate mount directory from the name. For example, `Media_Storage` mounts at `/Storage/Media_Storage`. The server generates the internal subvolume, checks for mount, label, and fstab conflicts, and writes a UUID-based mount entry.

The enrolled SSH account shown in the review manages the new mount's private `data` directory. The worker checks that the account can create directories and files, rename and move files, and delete its test files. The mount root remains root-owned, and the underlying empty directory is restricted while the filesystem is absent. Files discovers the new mount through the existing live inventory.

The final review shows exact devices and existing signatures. Acknowledge the data loss and type the exact storage name. Enter the Linux sudo password in the Storage authorization dialog. The server admits only the reviewed operation, checks hardware identity and usage again before formatting, and rejects protected, active, ambiguous or backup-referenced storage.

## Jobs and recovery

After acceptance, the systemd worker owns the operation separately from the SSH session. Returning to Storage shows the recorded job and completed stages. The worker creates a Btrfs filesystem and the selected subvolume, preserves a copy of fstab, validates a UUID-based entry, and verifies the live mount, filesystem, and account access. Review failed or interrupted operations before changing the selected devices. The helper retains the root-owned record in `/var/lib/nexora-storage-provision` and never automatically repeats formatting. Interrupted stages after formatting require administrator recovery.

Mounted Btrfs arrays with matching RAID profiles under `/Storage` display the last scrub status, progress, result and reported device error counters. Start and cancel are separately authorized through SSH and sudo. A start runs independently of the phone and uses Btrfs scrub with repair disabled. The filesystem must remain mounted while scrubbing. [Btrfs scrub behavior](https://btrfs.readthedocs.io/en/latest/btrfs-scrub.html)

## Wipe an unused physical drive

Under **Physical Drives**, choose **Wipe drive** for an eligible drive with existing signatures. Review the device path, serial number, and detected signatures. Type the exact device path and authorize using the existing sudo dialog. The persistent job clears filesystem signatures on the reviewed partitions before clearing the whole-drive signatures and partition table. Wipe completes without creating a replacement filesystem or mount.

The operation makes existing files inaccessible and clears only signatures. It does not overwrite the full drive for secure disposal. Mounted drives, protected partitions, registered backup disks and existing RAID members remain blocked. If a wipe stops after the first write, the drive stays reserved for administrator review. [wipefs manual](https://man.archlinux.org/man/wipefs.8.en)

## Delete a RAID array or standalone storage

Open **System → Storage** and choose **Delete RAID** or **Delete storage** from the relevant card. Select **Check storage** and authenticate with the administrator password. The dedicated SSH helper performs a read-only check from the host mount namespace. It checks whole-drive device identities, mount and bind use, running processes, rootless Podman definitions, systemd mounts, backup jobs, and Snapper. Protected, active, ambiguous, or unverified storage stays blocked.

Review the verified summary and choose the destructive action to submit the job. The second authorization uses the same pinned SSH and sudo mechanism. The first check only issues a short-lived, boot-bound inspection ticket for the enrolled account and exact filesystem proof. It does not submit a job. A new confirmation is required after the review expires or the storage changes.

The worker takes the existing storage and backup locks, rechecks dependencies and exact device identities, then retires the applicable startup mounts and local Snapper configuration. It unmounts normally and removes only the verified Btrfs signatures. Deletion makes existing files and snapshots inaccessible. It does not securely erase the physical data.

An accepted job survives SSH disconnects and app closure. Returning to Storage resumes the original operation by ID. Failed or interrupted jobs remain available for review. Android refreshes storage inventory after a successful operation. A partial job is never replayed. The root-owned records and mount configuration backups remain in `/var/lib/nexora-storage-provision`.

Run the standalone installer command above again with the same enrolled account to upgrade an existing installation. Fresh installations can select the optional storage management setup in the main installer. The standalone installer replaces the same helper modules and units, refreshes the report, and does not change the HTTPS service or sudo policy. Older clients can still use their existing mount-only standalone removal operation.

Non-destructive import of existing formatted drives remains pending. The standalone helper supports immediate children of `/Storage` with required boot mounts. Newly created volumes are available through the live Files mount inventory and the recorded writable path.
