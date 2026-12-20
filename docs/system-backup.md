# Nexora System Backup

System Backup manages Snapper restore points for the Btrfs subvolume mounted at `/`. Restore points help recover from accidental changes and problematic upgrades. Keep an independent backup for hardware failure and recovery outside the root filesystem. Root snapshots include files stored directly in that subvolume. Separately mounted filesystems and nested subvolumes such as Home, data drives, and some boot or application mounts are outside its coverage. [Snapper documentation](https://man.archlinux.org/man/snapper.8)

## Setup

The installer offers optional setup after the storage stage. It identifies the root filesystem and checks its Btrfs identity and existing Snapper layout. Unsupported filesystems continue through setup. Existing root Snapper configurations, snapshots, schedules, and retention are reused. A new compatible configuration uses native Snapper timers when there is no existing scheduling conflict. Automatic settings apply only to the root configuration, and no quotas are enabled by this feature.

The installer separately offers interactive operation enrollment for the paired local SSH account. Existing installations can run `deploy/backup/install.sh` and `deploy/backup/enroll.sh <paired-linux-account>` from a trusted checkout as an administrator. Enrollment installs a fixed helper and opts the account into a persistent systemd user manager. Reconnect after group membership is effective. Linux sudo policy still controls whether that account may perform administrative work. The HTTPS service retains its existing identity and privileges.

## Operations

Select **Create backup now** to take a read-only local restore point with a description and retention class, or run a configured independent root backup. Manual creation is available with a verified Snapper configuration even when the automatic timeline is disabled. Use **Backup settings** for schedules and retention and **Advanced details** for coverage, configuration, and helper diagnostics. [Snapper command reference](https://man.archlinux.org/man/snapper.8)

The Backup page lists the measured root filesystem, Snapper status, coverage, and observed restore points. System Backup is the default tab. Server Backup shows approved backup jobs for additional volumes and folders. The metadata collector runs independently of the phone and periodically publishes a bounded report readable by the unprivileged Go service. The report excludes snapshot file contents. Unavailable measurements remain unavailable. [Backup infrastructure setup and recovery](backup-infrastructure.md)

Create, edit, configure, compare, and delete requests open a persistent SSH job. Use **Open operation terminal** to respond to Linux sudo and installer prompts. Detaching leaves the job on the server. The app reads its recorded result after reconnecting. Configuration, retention and delete operations are checked before acting. Deletion excludes the live root, mounted snapshots, current or default snapshots, and pre/post pairs. Comparison returns aggregate change counts from Snapper. It has an output and time limit and stores no file paths.

When configured and supported, System Updates offers a restore-point option enabled by default. The persistent update worker creates a pre snapshot, runs the usual interactive full upgrade, and creates a linked post snapshot after success. Recognizable existing Snapper package hooks take precedence. If pre-snapshot creation fails, the terminal requires explicit confirmation before upgrading without a restore point. A failed post snapshot is reported in the terminal while preserving pacman's actual exit code.

Snapshot file browsing, per-file comparison and recovery are pending confined Files integration. Quota-dependent thresholds are shown when reported and are not editable from Nexora. Full operating system rollback requires a recovery procedure that matches the server's filesystem and boot layout.

## Repair an existing installation

From a trusted checkout on Arch, open a local terminal or the paired SSH Terminal. Run the standalone repair as the enrolled administrator and replace the example username.

```sh
sudo bash deploy/backup/repair.sh YOUR_PAIRED_LINUX_USER
```

Repair reinstalls the fixed helper and collector, restores enrollment, and can repair registered independent jobs and their report timer. It preserves existing Snapper configuration, registered policy and repositories. Reconnect SSH after enrollment and refresh Backup. An absent SSH executable and a helper that cannot produce status now have separate diagnostics.
