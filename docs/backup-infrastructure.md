# Independent root backup

The optional Arch installer stage registers the Btrfs subvolume mounted at `/` for independent replication. Choose a separately mounted LUKS-backed Btrfs destination and a schedule or manual operation. The installer verifies the mount and filesystem identities and reuses existing root policy. For protection against drive failure, use physically separate storage. Keep the destination's recovery material offline.

The root-only policy lives at `/etc/nexora/backup-jobs.json`. Independent replication validates the latest verified parent before an incremental send. It uses a full send when that parent is unavailable. Verified replicas and their required source parents are retained for administrator-managed retention. The ordinary Snapper timeline and cleanup settings continue to govern local root snapshots.

Open **Backup → Create backup now** to request a local root snapshot or choose a configured independent root destination. Manual creation is authorized on the Backup page and runs as a persistent server-side job. **Settings** shows local retention and registered root schedules. **Advanced details** shows recovery coverage and registered job history. The Go API serves bounded metadata only. [System Backup setup and repair](system-backup.md)

## Retire older Server Backup schedules

An upgraded installer can retire previously generated Nexora schedule timers for application, folder, and non-root storage backup jobs after administrator confirmation. It leaves existing job records, repositories, snapshots, credentials, and independently configured schedules in place. Review an unrecognized timer locally. Discover separately offers retirement of its legacy Immich database dump timer when detected. Immich's native backup configuration remains under Immich's administration.

## Recovery

Root replicas are stored under `NexoraBackups/System/<job-id>/snapshot-<id>/snapshot` on the approved destination. Each root replica includes a private `recovery-inventory.json` alongside the received snapshot with the package list, kernel, firmware mode when available, filesystem and partition identifiers, mount layout, fstab layout, and systemd unit inventory. Individual failed inventory probes are recorded. Separately mounted filesystems and nested subvolumes need their own protection. Files such as bootloader configuration outside the root subvolume need a separate backup.

On a rescue system, unlock and mount the destination using its separately retained recovery material. Use the recovery inventory to identify the surviving filesystems and recreate the required package and mount layout. Inspect the read-only replica before copying selected files to a new location. Review NetBird, SSH and TLS identities before transferring any server-specific state. Root replication does not reconstruct partitions or reinstall a bootloader.

Interrupted jobs appear in history. A new attempt revalidates the source, destination and last verified artifact before proceeding. Btrfs partial receives stay unpublished and need administrator review. Recovery export and file restore are pending.
