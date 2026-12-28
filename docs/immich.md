# Deploy Immich from Nexora Discover

Discover offers the Immich v4.0.0 deployment defined in the [reviewed catalog](../catalog/immich/release.json). It uses Immich's official Compose and environment assets, their pinned SHA-256 digests and upstream container image references. See the [official release](https://github.com/immich-app/immich/releases/tag/v4.0.0) and [Immich system requirements](https://docs.immich.app/install/requirements/).

## Enable Discover on Arch

1. Pair Nexora with the server and enroll the Android SSH key for the Linux account that owns rootless Podman. Keep SSH restricted to the intended NetBird administrator peers.
2. Run the Nexora installer. Install, Update and Repair deploy the backend and Discover together. They check the account and subordinate UID/GID ranges, install missing Arch packages, verify podman-compose 1.6.0 or newer and set up the server-side user manager.
3. In **Apps → Discover → Immich**, choose an installation drive and select **Install Immich**. The compatibility check previews the generated directory and port. Installation records the port it actually reserves.

Hosts need supported 64-bit Linux, two CPU cores, at least 6 GB of RAM, and sufficient local storage. 8 GB of RAM and SSD database storage are recommended. CPU machine learning requires the instruction support specified by the pinned Immich release. Machine learning enables facial recognition and smart search.

PostgreSQL requires local writable Btrfs, ext4 or XFS. Configuration, photo and video library, database and model cache use separate directories under `Applications/Immich` on the selected filesystem. A volume with a protected mount root can use its existing owner-writable `data` directory. When Discover offers **Prepare storage**, authorize the proposed private `app-data` directory with the paired Linux account in the app. The helper verifies the selected mount and creates access only for that account. The worker checks the reviewed containers' effective identities before startup and repairs verified application directories using rootless Podman's mappings. System storage uses a safe directory in the enrolled account's home. Nexora preserves Immich's native backup defaults for new installations. Existing deployments retain their directory layout. Review the native Immich backup setting before approving retirement of an earlier Nexora-owned database dump timer. Retirement preserves saved dumps and application settings.

## Private HTTPS access

Immich publishes only its web port to `127.0.0.1`. The allocator prefers 2283, observes IPv4 and IPv6 listeners and the enrolled owner's Podman mappings, and saves a reservation before the worker starts. Route a dedicated trusted HTTPS origin to the recorded loopback port using an existing reverse proxy bound to the server's NetBird address. Immich requires the origin root. The proxy certificate must validate on both the server and the Android device.

Stop and Remove clean up the verified exited container IDs through Podman. Start, Restart and Restore recheck the original IPv4 loopback port on the server. A same-number proxy on another address is independent. An unrelated listener on the same loopback or wildcard binding remains a conflict, and Nexora reports the owner when Linux exposes it. Update and Repair reconcile stale reservations after checking the stored project, containers and storage identity. The original assigned address is retained.

Review your existing proxy and NetBird access policy before configuring the URL. Restrict access to authorized administrator devices until you create Immich's first administrator account. The web or mobile Immich client owns this registration. Nexora does not hold that account's password.

Enter the existing trusted origin in the installer and type the private-access confirmation only after checking the proxy and peer policy. Use a hostname that resolves to the server’s NetBird address on the phone and the server. The worker pins the address for its Immich ping and retains normal HTTPS certificate validation. Nexora only shows **Open Immich** after that check succeeds. For an existing external proxy, the standalone Discover enrollment can add an origin after the proxy and peer policy are verified. If secure access is unavailable, the loopback deployment remains visible as **Configuration required**. The installer does not change proxy, DNS or NetBird rules.

## Installation and recovery

The SSH command submits a typed request to the worker running under the existing rootless Podman account. Deployment continues in the systemd user manager when the phone or SSH disconnects. The installer worker records the latest job and its stage in private server-side state under `~/.local/state/nexora-apps/immich`. The app checks that record before submitting another installation. It never starts a second job after an uncertain acknowledgement.

Installation progress appears on the Immich details page. The worker reports completed stages, verified configuration bytes and completed image pulls. Only verified application health reaches 100%. Use **View activity log** to see the current operation ID, stage receipts and available exit or timeout details.

Use **Cancel** to stop an unfinished fresh install and **Cancel and clean up** after a failure. Cleanup continues on the server and the app remains unavailable for reinstallation until the worker verifies release of its dedicated resources. Shared image cache entries and independently managed HTTPS routes are retained. Cancelling an update, restoration or start is available before the operation begins changing the installed application.

Use **Cancel installation** to stop a fresh installation and clean up resources belonging to that job. Server-side cleanup continues after leaving Discover. Discover blocks reinstallation while cleanup is pending and shows the recorded error if cleanup needs another attempt. Shared Podman images, independent proxy configuration and pre-existing application data are preserved.

If a job fails, open Discover to see the last recorded stage. Correct the underlying problem before retrying. The worker stops when an unrelated deployment is detected and leaves the Podman image store in place. Use the rootless account's user manager for troubleshooting.

```sh
systemctl --user status nexora-immich.service
systemctl --user list-units --all 'nexora-immich-operation-*.service'
```

Each deployment operation has its own transient user unit. Use the operation ID from Discover to identify its unit in the user journal. Podman's rootless port forwarder can remain with an exited worker, and the next operation uses a fresh unit. Older deployments used the fixed `nexora-immich-install.service` name.

The Compose service verifies the recorded storage and deployment before boot startup. When data mounts are unavailable, restore them first and then start the service. Apps Updates checks the official GitHub release for the managed installation and offers an update for the next compatible patch release. It stores GitHub's cache validator when present and observes rate-limit retry windows. Check failures have a retry action and details. When a server is running an older helper, those details identify the required Update or Repair. Review the official notes and confirm that both media and database are backed up. The worker downloads releases on the server, verifies the Compose and environment checksums published by GitHub, compares the generated configuration, pins the official new application image digests, and recreates the stack together. Supporting database and cache images stay at their verified versions. The running version, container health, bind mounts and private access are checked afterward. [Immich upgrade guidance](https://docs.immich.app/install/upgrading/)

If the release changes database or Compose requirements, skips versions, or lacks verifiable assets, the update is blocked with the reason. For v4.0.1, Nexora queries the running Immich database to verify VectorChord 0.4 or newer before making changes. A failed update that may have started a database migration requires operator recovery using the recorded activity, saved configuration and backup. [Immich v4.0.1 release notes](https://github.com/immich-app/immich/releases/tag/v4.0.1)

**Remove app** removes the verified Compose containers and project network and disables guarded startup. It keeps photos, the database, settings and the assigned port for **Restore app**. **Delete app and data** requires typing `DELETE IMMICH` and removes the dedicated verified one-drive installation. It rejects a changed identity, unexpected files at the application root and nested mounts, and never follows symlinks. It releases that installation's loopback reservation. Certificate Manager suspends an unavailable managed route on its next refresh. It keeps the HTTPS identity for a retained-data restore. Permanent removal of a certificate record uses the separate Certificate Manager authorization.
