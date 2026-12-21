# Private application certificates

**System → Certificates** discovers web services published by the enrolled rootless Podman account, groups Compose services, and shows the most recent server observation. The development menu also offers a simulated Certificates screen. Live status, authorization and job receipts travel over Nexora's existing pinned native SSH connection.

## Install or repair on Arch

Use the matching Android build, and enable the optional Certificate Manager stage in the Nexora installer. For an existing server with the prerequisite packages and the enrolled rootless owner already configured, run the stage from the same trusted checkout.

```sh
sudo bash deploy/certificates/install.sh PAIRED_LINUX_USER
systemctl status nexora-certificate-proxy.service nexora-certificate-refresh.timer
journalctl -u nexora-certificate-refresh.service -u nexora-certificate-proxy.service -n 40
```

The stage verifies the backend's enrolled NetBird address and interface, installs the fixed worker and schedules discovery and renewal. It uses Caddy, OpenSSL, Python, nftables and the existing Podman owner. The proxy runs as its own Linux user, with its administration socket accessible locally through a private runtime directory. The nftables guard restricts traffic to the enrolled interface and local loopback. Existing NetBird peer policy continues to apply.

## Enable and verify

Use **Enable HTTPS** on the detected application's certificate card and confirm the selected port. The app authorizes the fixed job with the enrolled account's interactive sudo prompt. The worker checks the current published binding, reserves a high port, issues an IP-SAN leaf and reloads Caddy. It verifies the exact certificate and a proxied HTTP response before showing the URL. HTTPS upstreams must pass normal verification for the observed local address. Caddy handles WebSockets and streaming through the same route. The private URL uses the NetBird IPv4 address and a port from 18443–18542. The range is separate from the existing Immich application allocator. [Caddy reverse proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)

Open **Certificate authority → Trust this server**. The guide shows the fingerprint and lets you save the **public** application CA certificate. Compare its SHA-256 fingerprint with the server before importing it into the client trust store. Browser and Android app trust settings can differ. After importing it, open the URL from an authorized NetBird peer and verify that the browser accepts both the CA chain and IP address. Discover uses the verified managed URL for its recorded Immich port. The Go API keeps its existing HTTPS certificate and pin.

The server reconciles routes against live endpoint identity at proxy startup and on the timer. It suspends a route whose published port or binding can no longer be verified. If a container publishes direct HTTP on a wildcard or NetBird address, Certificates flags that exposure. Change the application's reviewed Compose binding to loopback as a separate maintenance operation.

## Renew or remove

Use **Renew** or **Delete** beside the chosen endpoint on its application card. Tap the card to see validity and the private URL. Leaf certificates last 90 days and become eligible for scheduled renewal after 60 days. Renewal preserves the URL. An explicit removal deletes the managed route and leaf files and releases its port. Container data and external certificates remain under their original owners. Removal does not revoke previously issued copies.

After removing managed routes, **Rotate CA** under the authority's **Advanced details** can generate a replacement CA under a separate confirmed administrator job. Export the new public CA and update trust on clients before re-enabling routes. The previous CA generation is kept in protected server storage.

An accepted job continues after the phone disconnects. Use the Certificates page to recover its status. Private DNS hostname provisioning and automatic container-binding migration are outside this implementation.
