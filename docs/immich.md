# Deploy Immich from Nexora Discover

Discover offers the Immich v4.0.0 deployment defined in the [reviewed catalog](../catalog/immich/release.json). It uses Immich's official Compose and environment assets, their pinned SHA-256 digests and upstream container image references. See the [official release](https://github.com/immich-app/immich/releases/tag/v4.0.0) and [Immich system requirements](https://docs.immich.app/install/requirements/).

## Enable Discover on Arch

1. Pair Nexora with the server and enroll the Android SSH key for the Linux account that owns rootless Podman. Keep SSH restricted to the intended NetBird administrator peers.
2. Run the Nexora installer and approve the optional Discover stage. It checks the local account and subordinate UID/GID ranges, installs missing Arch packages using the local pacman database, and verifies the rootless Compose provider. Nexora requires podman-compose 1.6.0 or newer for guarded bind mounts. Approve user lingering if the account's systemd user manager must stay available after SSH logout and start at boot.
3. Optionally enable Nexora's Podman inventory and approve read-only visibility for the same account. Existing Podman policies and workloads stay under local administration.
4. In **Apps → Discover → Immich**, choose the media, database and backup locations, review compatibility checks, and start installation. Use the existing Files unlock to choose a custom directory. Paths must stay within the selected mounted storage.

Hosts need supported 64-bit Linux, two CPU cores, at least 6 GB of RAM, and sufficient local storage. 8 GB of RAM and SSD database storage are recommended. CPU machine learning requires the instruction support specified by the pinned Immich release. Machine learning enables facial recognition and smart search.

Photo and database locations can be on different drives. PostgreSQL requires a writable local Btrfs, ext4 or XFS filesystem. Nexora creates dedicated `nexora-immich` data directories inside the selected parent folders. It will reuse only directories claimed by the exact saved job. The Nexora timer writes private, completed PostgreSQL dumps to the selected backup location. Daily runs occur at 03:30 in the selected time zone. Weekly runs occur at that time on Sundays. The default retains up to seven recent days, four weeks and three months of dumps, with overlapping periods deduplicated. Nexora disables Immich’s duplicate automatic database dump schedule through the supported system configuration setting. [Immich backup settings](https://docs.immich.app/install/config-file/) The app checks whether the database and backups share backing storage when it can identify the devices. A database backup covers metadata and account state. Protect the media files with a separate backup. RAID does not replace an independent backup.

## Private HTTPS access

Immich publishes only its web port to `127.0.0.1`. The default upstream port is 2283. Route a dedicated trusted HTTPS origin to that loopback port using an existing reverse proxy bound to the server's NetBird address. Immich requires the origin root. The proxy certificate must validate on both the server and the Android device.

Review your existing proxy and NetBird access policy before configuring the URL. Restrict access to authorized administrator devices until you create Immich's first administrator account. The web or mobile Immich client owns this registration. Nexora does not hold that account's password.

Enter the existing trusted origin in the installer and type the private-access confirmation only after checking the proxy and peer policy. Use a hostname that resolves to the server’s NetBird address on the phone and the server. The worker pins the address for its Immich ping and retains normal HTTPS certificate validation. Nexora only shows **Open Immich** after that check succeeds. If you configure the proxy later, rerun the optional Discover installer stage to add an origin. If secure access is unavailable, the loopback deployment remains visible as **Configuration required**. The installer does not change proxy, DNS or NetBird rules.

## Installation and recovery

The SSH command submits a typed request to the worker running under the existing rootless Podman account. Deployment continues in the systemd user manager when the phone or SSH disconnects. The installer worker records the latest job and its stage in private server-side state under `~/.local/state/nexora-apps/immich`. The app checks that record before submitting another installation. It never starts a second job after an uncertain acknowledgement.

If a job fails, open Discover to see the last recorded stage. Correct the underlying problem before retrying. The worker keeps existing data and stops when an older or unrelated deployment is detected. It never prunes the Podman store or deletes media and database directories. Use the rootless account's user manager for troubleshooting.

```sh
systemctl --user status nexora-immich.service
systemctl --user status nexora-immich-install.service
systemctl --user list-timers nexora-immich-backup.timer
```

The Compose service verifies the recorded storage and deployment before boot startup. When data mounts are unavailable, restore them first and then start the service. Discover displays the installed release. Use a reviewed coordinated upgrade for Immich and its supporting containers. The registry update action stays unavailable for this deployment.
