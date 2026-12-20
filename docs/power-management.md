# Graceful server power

The installer offers an explicit opt-in when deploying Nexora. Approval installs Arch's polkit package when needed and publishes a root-managed rule under /etc/polkit-1/rules.d. The rule grants the dedicated nexora account within nexora.service with NoNewPrivileges only logind's normal reboot and power-off actions. Logind can still refuse a request for inhibitors, additional sessions or local policy. The API uses fixed noninteractive D-Bus calls with no shell-supplied arguments. It does not grant sudo, systemd unit control or inhibitor overrides.

The existing service starts at boot and orders itself after the detected native NetBird unit. Nexora retries failed starts until its configured address is available. The installer preserves CA files and the administrator database. Existing installations receive the rule only by opting in on an installer run. Remove the Nexora rule to revoke the facility independently of app pairing.

Before dispatch, Nexora checks package lock presence, active Nexora deployment and storage locks, MD maintenance, known active backup or maintenance units and shutdown inhibition. Other maintenance jobs should use a systemd shutdown inhibitor. Checks are sampled and logind enforces its protections when called.

An accepted operation is recorded in the backend and journal before a short acknowledgement window. Tickets are issued only to authenticated sessions, expire in 90 seconds, are bound to the session digest and are single use. The backend serializes requests, does not persist a queue and reports subsequent dispatch failure. Restart success requires a changed boot ID over the verified connection. Shutdown-related loss of contact shows offline and cannot establish hardware power state.

Android uses its existing pairing and sign-in state. During expected disconnection it shows the retained CPU and RAM readings as stale and probes at increasing intervals up to 30 seconds while foregrounded. The notification inbox deduplicates request, outcome and recovery records by request ID. The app never retries a mutation automatically.

[Systemd logind authorization and inhibitors](https://freedesktop.org/software/systemd/man/latest/org.freedesktop.login1.html)
