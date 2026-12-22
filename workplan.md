# Nexora installer workplan

- [x] Keep the current Go backend, rootless Compose, monitoring, TLS pairing and NetBird firewall architecture.
- [x] Add a read-only host preflight, an interactive setup flow and maintenance actions for existing installs.
- [x] Keep disk formatting outside normal installer operation. Preserve filesystems, application data and server identity.
- [x] Verify local API activation and monitoring. Verify a newly provisioned administrator through trusted HTTPS.
- [x] Add private diagnostic stage logs and beginner documentation.
- [ ] Run disposable Arch VM installation and reboot scenarios on x86-64 and AArch64, including recovery, varied Btrfs layouts, existing NetBird and Podman, and phone pairing.
