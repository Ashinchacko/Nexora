# Nexora installer workplan

- [x] Keep the current Go backend, rootless Compose, monitoring, TLS pairing and NetBird firewall architecture.
- [x] Add a read-only host preflight, an interactive setup flow and maintenance actions for existing installs.
- [x] Keep disk formatting outside normal installer operation. Preserve filesystems, application data and server identity.
- [x] Verify local API activation and monitoring. Verify a newly provisioned administrator through trusted HTTPS.
- [x] Add private diagnostic stage logs and beginner documentation.
- [ ] Run disposable Arch VM installation and reboot scenarios on x86-64 and AArch64, including recovery, varied Btrfs layouts, existing NetBird and Podman, and phone pairing.

## Discover and Apps Updates

- [x] Pin lifecycle and recovery checks to the saved IPv4 loopback address and Compose project.
- [x] Discover compatible GitHub releases and check assets, configuration, migration requirements and runtime version.
- [x] Distinguish retained-data removal from typed deletion of a verified application directory.
- [x] Refresh the existing Discover helper through installer maintenance actions.
- [ ] Exercise fresh and upgraded Nexora, the real rootless Immich stack through HTTPS, release upgrade, deletion, reinstallation and reboot in a disposable Arch environment.
