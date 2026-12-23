# Deploy Immich from Nexora Discover

Discover offers the Immich v4.0.0 deployment defined in the [reviewed catalog](../catalog/immich/release.json). It uses Immich's official Compose and environment assets, their pinned SHA-256 digests and upstream container image references. See the [official release](https://github.com/immich-app/immich/releases/tag/v4.0.0) and [Immich system requirements](https://docs.immich.app/install/requirements/).

## Enable Discover on Arch

1. Pair Nexora with the server and enroll the Android SSH key for the Linux account that owns rootless Podman. Keep SSH restricted to the intended NetBird administrator peers.
2. Run the Nexora installer and approve the optional Discover stage. It checks the local account and subordinate UID/GID ranges, installs missing Arch packages using the local pacman database, and verifies the rootless Compose provider. Nexora requires podman-compose 1.6.0 or newer for guarded bind mounts. Approve user lingering if the account's systemd user manager must stay available after SSH logout and start at boot.
3. Optionally enable Nexora's Podman inventory and approve read-only visibility for the same account. Existing Podman policies and workloads stay under local administration.
4. In **Apps → Discover → Immich**, choose an installation drive and select **Install Immich**. The compatibility check previews the generated directory and port. Installation records the port it actually reserves.

Hosts need supported 64-bit Linux, two CPU cores, at least 6 GB of RAM, and sufficient local storage. 8 GB of RAM and SSD database storage are recommended. CPU machine learning requires the instruction support specified by the pinned Immich release. Machine learning enables facial recognition and smart search.

PostgreSQL requires local writable Btrfs, ext4 or XFS. Configuration, photo and video library, database and model cache use separate directories under `Applications/Immich` on the selected filesystem. A volume with a protected mount root can use its existing owner-writable `data` directory. System storage uses a safe directory in the enrolled account's home. Nexora preserves Immich's native backup defaults for new installations. Existing deployments retain their directory layout. Review the native Immich backup setting before approving retirement of an earlier Nexora-owned database dump timer. Retirement preserves saved dumps and application settings.

## Private HTTPS access

Immich publishes only its web port to `127.0.0.1`. The allocator prefers 2283, observes IPv4 and IPv6 listeners and the enrolled owner's Podman mappings, and saves a reservation before the worker starts. Route a dedicated trusted HTTPS origin to the recorded loopback port using an existing reverse proxy bound to the server's NetBird address. Immich requires the origin root. The proxy certificate must validate on both the server and the Android device.

Stop and Restart wait for the recorded Compose containers to exit and for the IPv4 loopback socket to become reusable. A proxy on another IP address can use the same port number. A listener occupying `127.0.0.1` or a conflicting wildcard binding still blocks Start. When Linux exposes a listener's process name to the enrolled user, the error includes it. The worker can restore a missing reservation from a verified saved deployment when that exact port remains available. Existing applications receive the updated helper through the main installer's Update or Repair option.

Review your existing proxy and NetBird access policy before configuring the URL. Restrict access to authorized administrator devices until you create Immich's first administrator account. The web or mobile Immich client owns this registration. Nexora does not hold that account's password.

Enter the existing trusted origin in the installer and type the private-access confirmation only after checking the proxy and peer policy. Use a hostname that resolves to the server’s NetBird address on the phone and the server. The worker pins the address for its Immich ping and retains normal HTTPS certificate validation. Nexora only shows **Open Immich** after that check succeeds. If you configure the proxy later, rerun the optional Discover installer stage to add an origin. If secure access is unavailable, the loopback deployment remains visible as **Configuration required**. The installer does not change proxy, DNS or NetBird rules.

## Installation and recovery

The SSH command submits a typed request to the worker running under the existing rootless Podman account. Deployment continues in the systemd user manager when the phone or SSH disconnects. The installer worker records the latest job and its stage in private server-side state under `~/.local/state/nexora-apps/immich`. The app checks that record before submitting another installation. It never starts a second job after an uncertain acknowledgement.

If a job fails, open Discover to see the last recorded stage. Correct the underlying problem before retrying. The worker stops when an unrelated deployment is detected and leaves the Podman image store in place. Use the rootless account's user manager for troubleshooting.

```sh
systemctl --user status nexora-immich.service
systemctl --user status nexora-immich-install.service
```

The Compose service verifies the recorded storage and deployment before boot startup. When data mounts are unavailable, restore them first and then start the service. Apps Updates checks the official GitHub release for the managed installation and offers an update for the next compatible patch release. Review the official notes and confirm that both media and database are backed up. The worker downloads releases on the server, verifies the Compose and environment checksums published by GitHub, compares the generated configuration, pins the official new application image digests, and recreates the stack together. Supporting database and cache images stay at their verified versions. The running version, container health, bind mounts and private access are checked afterward. [Immich upgrade guidance](https://docs.immich.app/install/upgrading/)

If the release changes database or Compose requirements, skips versions, or lacks verifiable assets, the update is blocked with the reason. For v4.0.1, Nexora queries the running Immich database to verify VectorChord 0.4 or newer before making changes. A failed update that may have started a database migration requires operator recovery using the recorded activity, saved configuration and backup. [Immich v4.0.1 release notes](https://github.com/immich-app/immich/releases/tag/v4.0.1)

**Remove app** removes the verified Compose containers and project network and disables guarded startup. It keeps photos, the database, settings and the assigned port for **Restore app**. **Delete app and data** requires typing `DELETE IMMICH` and removes the dedicated verified one-drive installation. It rejects a changed identity, unexpected files at the application root and nested mounts, and never follows symlinks. It releases that installation's loopback reservation. HTTPS records live in the separately authorized Certificate Manager, where a retired certificate or endpoint can be removed explicitly.
