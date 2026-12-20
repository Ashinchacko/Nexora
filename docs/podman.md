# Apps and Podman on Arch Linux

**Apps → Discover** contains the Immich catalog and a separate **Registered links** page for your existing browser shortcuts. A link records the runtime context and resource identity. A recreated container can have a new ID, so relink the entry if its old container disappears. Android uses the system browser and its normal certificate validation. Removing a registered link only removes the shortcut.

Nexora provisions Immich through rootless Podman Compose. The optional broker displays the deployment's real containers and user service when its owner is an authorized rootless context. Its images, volumes and networks appear in the existing resource views. Immich's containers require a coordinated manual update and individual lifecycle operations are disabled.

## Enable the local broker

Opt into Podman setup in the Arch installer. The installer uses Arch's existing package database to install Podman when missing, preserves runtime configuration, and enables `nexora-podman.socket`. If Podman is already installed, the stage can also be run by a local administrator from a trusted checkout after updating Nexora's backend.

```sh
sudo bash deploy/podman/install.sh
```

The HTTPS backend runs as `nexora` and uses a mode `0660` Unix socket at `/run/nexora-podman.sock` for the broker's typed request protocol. The root-owned, socket-activated broker runs the fixed operations in the configured owner's Linux context. The HTTPS process gets no sudo capability, Podman socket or new listener. Android still uses paired administrator HTTPS over NetBird.

## Authorize owners and operations

The installer initializes `/etc/nexora/podman/contexts.json` as an empty mode `0600` policy owned by root. Use the local console or an independent admin session to review and edit it. A context ID is a stable name beginning with a lowercase letter and containing up to 32 lowercase letters, numbers or hyphens. Each configured Linux UID must match its local account. Use `root` with UID 0 for system Quadlet and rootful Podman. For a rootless context, its user manager and runtime directory must be available. Keep that user's normal Podman configuration and subuid/subgid mappings. Configure systemd lingering separately if you want the user manager to stay active outside login sessions.

```json
{
  "contexts": [
    {
      "id": "media-user",
      "owner": "media",
      "uid": 1001,
      "service_actions": ["example-media.service"],
      "update_services": ["example-media.service"]
    },
    {
      "id": "system",
      "owner": "root",
      "uid": 0
    }
  ]
}
```

Replace the example account and unit with verified local values. Up to eight contexts can be configured. Omitted action lists give read-only inventory. Use `container_actions` or `pod_actions` only for confirmed independent resources, with each full 64-character lowercase hexadecimal ID. Use `service_actions` for explicitly authorized concrete Podman unit names. Quadlet system and user units must be managed under their own systemd managers. A system unit configured to run Podman as a different Unix user is outside this management path. The runtime screens distinguish these ownership boundaries and leave ambiguous associations unmanageable. Authorize only units whose dependencies and stop behavior you have reviewed.

```sh
sudo /usr/local/bin/nexora-server --mode=podman-policy-check
sudo systemctl restart nexora-podman.service
```

Reload only when there are no active operations. The socket starts the broker on demand. For a connection error, check the socket and broker state first, then the intended owner’s user manager and Podman configuration. If the server has Podman but no configured owners, use the local policy to opt into inventory. The helper leaves vendor and user Quadlet definitions, Podman network configuration and scheduled update units under local control.

## Update a supported workload

**Updates → Check for updates** uses Podman’s registry dry run in the configured owner context. Status is cached so opening the tab does not automatically contact registries. The backend separates successful checks, registry failures and configurations that require a manual update.

An in-app update requires an explicitly listed `update_services` unit, a suitable running registry-policy container, verified unit binding, and a Podman version with supported single-container filtering. The broker runs a dry run against the full ID and verifies the report before an apply. It rejects pinned images, shared images and services, pods, coordinated configurations, and ambiguous targets for automatic application. An authorized operator should still review application compatibility, external consumers and backups before enabling the unit, since runtime metadata cannot prove that the application is operationally independent.

The confirmation shows the local and registry reference, affected workload, associated unit and expected downtime. Podman performs the download and service restart in one native call with rollback enabled. Nexora then verifies service activation, replacement image and configured health. Jobs continue when Android disconnects. If the HTTPS process restarts before recording completion, Nexora reports an unverified outcome and the operator should inspect the workload before retrying. A Podman image rollback cannot reverse writes to application data or database migrations.

Registry access uses the owner’s existing Podman authentication with TLS verification. Secrets and raw inspect data are excluded from the API. Workload log viewers are bounded and selectable. Applications should avoid writing secrets to their own standard streams.
