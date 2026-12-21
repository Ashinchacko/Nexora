# Apps and Podman on Arch Linux

**Apps → Discover** contains the Immich catalog and a separate **Registered links** page for your existing browser shortcuts. A link records the runtime context and resource identity. A recreated container can have a new ID, so relink the entry if its old container disappears. Android uses the system browser and its normal certificate validation. Removing a registered link only removes the shortcut.

Nexora provisions Immich through rootless Podman Compose. The broker displays the enrolled user's containers, pods, images, volumes and networks. Updates groups Immich into one application with its official release and review link. Its coordinated release upgrade requires operator review.

## Enable the local broker

Opt into Podman setup in the Arch installer. It installs Podman, podman-compose, Skopeo and shadow when needed and offers enrollment for the paired SSH account. For an existing installation, first publish the matching backend binary through Nexora's existing upgrade procedure, then run the standalone stage from the same trusted checkout. That stage expects the listed dependencies and a non-root Linux account with subordinate UID and GID mappings.

```sh
sudo bash deploy/podman/install.sh PAIRED_LINUX_USER
```

The stage verifies the selected account's rootless Podman store and Compose provider, enables the socket and check timer, and offers separate permission for management. If an older broker is running, restart its service after current jobs finish to load the updated binary. The Go HTTPS service runs as `nexora` and communicates over the mode `0660` socket at `/run/nexora-podman.sock`. The broker runs fixed commands in the enrolled user's Linux context. Android uses paired administrator HTTPS over NetBird.

An HTTP 404 on `/api/v1/podman/status` warrants checking the deployed backend version and reverse-proxy routing first. A current backend distinguishes an unavailable broker, unreadable policy and a valid policy with no enrolled owners. To verify the installation on Arch, check the socket and timer, then run one check from the local console.

```sh
systemctl status nexora-podman.socket nexora-podman-check.timer
sudo /usr/local/bin/nexora-server --mode=podman-policy-check
sudo systemctl start nexora-podman-check.service
journalctl -u nexora-podman-check.service -u nexora-podman.service -n 40
```

## Authorize owners and operations

The installer stores the mode `0600`, root-owned enrollment policy at `/etc/nexora/podman/contexts.json`. Each Linux UID must match its local account. The broker serves rootless contexts and reloads the policy on each request. Inventory and scheduled checks are available after enrollment. Use `manage_resources` to authorize validated operations on independent resources.

```json
{
  "contexts": [
    {
      "id": "media-user",
      "owner": "media",
      "uid": 1001,
      "manage_resources": true,
      "service_actions": ["example-media.service"],
      "update_services": ["example-media.service"]
    }
  ]
}
```

Replace the example account and unit with verified local values. Omit management options for read-only inventory. Existing per-ID allowlists permit basic lifecycle operations, and `service_actions` authorizes concrete Podman unit names. Managed Compose resources and default networks have additional protections. Resource removal uses Podman's non-forced operations. Volume removal requires direct confirmation, and container removal retains associated volumes. The APK displays actions returned by the broker for each resource.

```sh
sudo /usr/local/bin/nexora-server --mode=podman-policy-check
sudo systemctl restart nexora-podman.service
```

## Update a supported workload

An existing server can apply a checksummed repair bundle with the included activation script through interactive sudo. The repair replaces only a matching stock checker unit, preserves the owner policy and backs up the existing backend and units. A failed scheduled scan retries after 15 minutes subject to the service start limit. To run a staged backend's read-only registry check as the authorized rootless owner, use `./nexora-server --mode=podman-registry-check-local`. The local mode uses the same registry scan and exits unsuccessfully for an incomplete result.

**Apps → Updates** uses a six-hour systemd timer and supports manual refresh. Skopeo fetches manifests and image configuration for the installed platform with TLS verification. The checker caches results and distinguishes complete checks, stale data, registry authentication failures, rate limits and manual review. Immich's official GitHub release is checked as a coordinated application candidate. [Skopeo inspect manual](https://man.archlinux.org/man/skopeo-inspect.1.en) · [Immich upgrade instructions](https://docs.immich.app/install/upgrading/)

An in-app update requires an explicitly listed `update_services` unit, a suitable running registry-policy container, verified unit binding, and a Podman version with supported single-container filtering. The broker runs a dry run against the full ID and verifies the report before an apply. It rejects pinned images, shared images and services, pods, coordinated configurations, and ambiguous targets for automatic application. An authorized operator should still review application compatibility, external consumers and backups before enabling the unit, since runtime metadata cannot prove that the application is operationally independent.

The confirmation shows the local and registry reference, affected workload, associated unit and expected downtime. The broker checks free space and delegates the download and restart to Podman's native rollback path, then verifies service activation, a changed image and configured health. Android disconnection and HTTPS restart preserve the original job. If the broker itself restarts during application, inspect the service before retrying. Review database migration recovery separately from image rollback. Compose release execution and bulk Update all require a reviewed upgrade procedure before they can be offered. [Podman auto-update manual](https://docs.podman.io/en/latest/markdown/podman-auto-update.1.html)

Registry access uses the owner’s existing Podman authentication with TLS verification. Secrets and raw inspect data are excluded from the API. Workload log viewers are bounded and selectable. Applications should avoid writing secrets to their own standard streams.
