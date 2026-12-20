# Nexora backup infrastructure

The optional Arch installer stage registers sources after storage and Snapper setup. Select an exact source, a destination, and a schedule or manual operation. Confirm each scope and the complete policy. The installer checks existing mounts and offers presets or custom schedules. It preserves existing policy on reruns. For a supported independent job, use a separate filesystem and confirm physical separation if the backup must survive a drive failure. The initial jobs queue after backend setup and pairing have completed.

| Protection | Scope and format | Retention |
| --- | --- | --- |
| Local Snapper | A mounted Btrfs subvolume with a compatible Snapper configuration. A managed schedule requires that configuration's native timeline to be disabled. | The worker selects eligible single snapshots tagged with its job ID and preserves the newest restore point. |
| Btrfs replica | A whole approved subvolume sent to a separate, mounted, LUKS-backed Btrfs filesystem. The worker validates the newest verified parent before an incremental send and falls back to a full send if the parent is unavailable. | Verified replicas and source parents are preserved for administrator-managed retention. |
| Restic folder | An explicitly selected folder and optional exclusions. Source and destination identities and the encrypted repository ID are checked at run time. Existing repositories can be adopted, or a new repository can be explicitly initialized. | Snapshots and repository contents are preserved for administrator-managed retention. |

The root policy is stored at `/etc/nexora/backup-jobs.json`. Restic password files are root-only under `/etc/nexora/backup-secrets`. Keep an offline copy of the Restic recovery credential and the independently managed LUKS recovery material before relying on these jobs. Android and the Go service receive metadata only. The installer preserves native Snapper jobs, and the new timers run independently of Android and NetBird.

On the paired phone, open **Backup**. Jobs covering `/` appear under **System Backup** and other approved paths appear under **Server Backup**. **Create backup now** can run a selected source or all registered Server Backup sources. Enrolled users authorize creation directly on the Backup page through a dedicated SSH sudo session. The durable operation reports its stage and records the result of each selected source. An independent backup is complete only when its existing runner verifies the destination artifact. [Standalone helper repair](system-backup.md#repair-an-existing-installation)

**Backup settings** can enable, disable or change registered schedules. Managed local snapshots also support retention counts and presets. Independent backup destinations come from administrator-approved registrations. Creating a repository, replacing a destination or configuring independent pruning still requires server-side administration.

On servers with the separate Nexora Discover deployment, an enrolled Immich database backup can use its existing rootless PostgreSQL worker. Its schedule remains in Discover. The configuration is listed separately when its exact project directory is already a registered encrypted Restic source. Manual operations follow those approved scopes and do not add container images or media directories.

## Recovery

Root replicas are stored under `NexoraBackups/System/<job-id>/snapshot-<id>/snapshot` on the approved destination. Each root replica includes a private `recovery-inventory.json` alongside the received snapshot with the package list, kernel, firmware mode when available, filesystem and partition identifiers, mount layout, fstab layout, and systemd unit inventory. Individual failed inventory probes are recorded. Separately mounted filesystems and nested subvolumes need their own protection. Files such as bootloader configuration outside the root subvolume need a separate backup.

On a rescue system, unlock and mount the destination using its separately retained recovery material. Use the recovery inventory to identify the surviving filesystems and recreate the required package and mount layout. Inspect the read-only replica before copying selected files to a new location. Review NetBird, SSH and TLS identities before transferring any server-specific state. Root replication does not reconstruct partitions or reinstall a bootloader.

For Restic, use the recorded repository and recovery password with the official Restic client. Use `restic snapshots` to identify the needed snapshot, then restore selected files into a new recovery directory. Verify the result there before copying it to the intended destination.

Interrupted jobs appear in history. A new attempt revalidates the source, destination and last verified artifact before proceeding. Btrfs partial receives stay unpublished and need administrator review. In-app source registration, recovery export and file restore are pending.
