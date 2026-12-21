"""Discover web ports exclusively from the enrolled owner's running containers."""

import concurrent.futures
import hashlib
import ipaddress
import json
import os
import pathlib
import pwd
import re
import selectors
import socket
import ssl
import subprocess
import time


class DiscoveryError(Exception):
    pass


OVERLAY = ipaddress.IPv4Network("100.64.0.0/10")
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
OWNER = re.compile(r"[a-z_][a-z0-9_-]{0,31}")
INTERFACE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,14}")
CONTAINER_ID = re.compile(r"[a-f0-9]{64}")
HTTP_STATUS = re.compile(rb"HTTP/1\.[01] [1-5][0-9]{2}(?: |\r)")
INTERNAL_ROLE = re.compile(
    r"(?:^|[-_.])(postgres(?:ql)?|mariadb|mysql|redis|valkey|memcached|mongodb|"
    r"machine[-_]learning|openssh|sshd|database|cache|db|ml)(?:$|[-_.])", re.I
)
PORT_SPEC = re.compile(r"([1-9][0-9]{0,4})/tcp")
RESERVED = {22, 2375, 2376, 3306, 5432, 6379, 8443, 11211, 27017}
ENVIRONMENT = {"PATH": "/usr/bin", "LANG": "C.UTF-8"}
PROJECTION = (
    '{{json .ID}} {{json .Name}} {{json .ImageName}} {{json .State.Running}} '
    '{{json .IsInfra}} {{json .Config.Labels}} {{json .NetworkSettings.Ports}}'
)


def bounded_command(args, *, timeout=4, limit=262144):
    """Keep subprocess stdout bounded before parsing untrusted CLI output."""
    try:
        with subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, env=ENVIRONMENT) as child:
            output = bytearray()
            deadline = time.monotonic() + timeout
            try:
                with selectors.DefaultSelector() as selector:
                    selector.register(child.stdout, selectors.EVENT_READ)
                    while True:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0 or not selector.select(remaining):
                            raise DiscoveryError("Application inspection timed out.")
                        chunk = os.read(child.stdout.fileno(), min(16384, limit + 1 - len(output)))
                        if not chunk:
                            break
                        output.extend(chunk)
                        if len(output) > limit:
                            raise DiscoveryError("Application inspection exceeded its output limit.")
                if child.wait(timeout=max(0, deadline - time.monotonic())) != 0:
                    raise DiscoveryError("Application inspection command failed.")
            finally:
                if child.poll() is None:
                    child.kill()
            return bytes(output)
    except (OSError, subprocess.SubprocessError) as error:
        raise DiscoveryError("Application inspection command failed.") from error


def verify_netbird(policy):
    try:
        address = ipaddress.IPv4Address(policy["address"])
        interface = policy["interface"]
        if address not in OVERLAY or not INTERFACE.fullmatch(interface):
            raise ValueError()
        result = json.loads(bounded_command(
            ["/usr/bin/ip", "-j", "-4", "addr", "show", "dev", interface], limit=32768
        ))
        if not any(row["ifname"] == interface and any(
            item.get("family") == "inet" and item.get("local") == str(address)
            for item in row["addr_info"]
        ) for row in result):
            raise ValueError()
    except (ValueError, KeyError, TypeError, DiscoveryError) as error:
        raise DiscoveryError("The configured NetBird interface and IPv4 address could not be verified.") from error
    return str(address)


def podman_owner(policy):
    try:
        owner, uid = policy["owner"], policy["uid"]
        if not OWNER.fullmatch(owner) or owner == "nexora" or type(uid) is not int or not 1000 <= uid < 65534:
            raise ValueError()
        account = pwd.getpwuid(uid)
        runtime = pathlib.Path(f"/run/user/{uid}")
        if account.pw_name != owner or not pathlib.Path(account.pw_dir).is_absolute():
            raise ValueError()
        if runtime.is_symlink() or not runtime.is_dir() or runtime.stat().st_uid != uid:
            raise ValueError()
        if runtime.stat().st_mode & 0o022:
            raise ValueError()
    except (KeyError, ValueError, TypeError, OSError) as error:
        raise DiscoveryError("The configured rootless account or its systemd user runtime is unavailable.") from error
    return [
        "/usr/bin/runuser", "-u", owner, "--", "/usr/bin/env", "-i", "PATH=/usr/bin", "LANG=C.UTF-8",
        f"HOME={account.pw_dir}", f"USER={owner}", f"LOGNAME={owner}", f"XDG_RUNTIME_DIR={runtime}",
        f"DBUS_SESSION_BUS_ADDRESS=unix:path={runtime}/bus", "/usr/bin/podman",
    ]


def rows(policy, include_stopped=False):
    command = podman_owner(policy)
    scope = ["--all"] if include_stopped else []
    output = bounded_command(command + ["ps", *scope, "--no-trunc", "--format", "{{.ID}}"], limit=32768)
    try:
        ids = output.decode("ascii").splitlines()
    except UnicodeDecodeError as error:
        raise DiscoveryError("Podman returned an invalid container inventory.") from error
    if len(ids) > 128 or len(set(ids)) != len(ids) or any(not CONTAINER_ID.fullmatch(i) for i in ids):
        raise DiscoveryError("Podman returned an invalid or oversized container inventory.")
    decoder = json.JSONDecoder()
    for offset in range(0, len(ids), 32):
        batch = ids[offset:offset + 32]
        inspected = bounded_command(command + ["container", "inspect", "--format", PROJECTION, "--", *batch])
        try:
            for line in inspected.decode("utf-8").split("\n"):
                if not line:
                    continue
                values = []
                for _ in range(7):
                    value, end = decoder.raw_decode(line.lstrip())
                    values.append(value)
                    line = line.lstrip()[end:]
                if line.strip() or values[0] not in batch:
                    raise ValueError()
                yield values
        except (TypeError, ValueError) as error:
            raise DiscoveryError("Podman returned invalid container inspection data.") from error


def identifier(*fields):
    return hashlib.sha256("\0".join(str(field) for field in fields).encode()).hexdigest()[:32]


def number(value):
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,4}", value):
        value = int(value)
    return value if type(value) is int and 1 <= value <= 65535 else None


def published_ports(policy):
    for _, _, _, _, _, _, ports in rows(policy, include_stopped=True):
        if not isinstance(ports, dict):
            continue
        for bindings in ports.values():
            if not isinstance(bindings, list):
                continue
            for entry in bindings:
                port = number(entry.get("HostPort")) if isinstance(entry, dict) else None
                if port is not None:
                    yield port


def binding_host(value, overlay):
    if value in {"", "0.0.0.0"}:
        return "127.0.0.1", True
    if value == "::":
        return "::1", True
    if "%" in value:
        return None
    try:
        address = ipaddress.ip_address(value)
    except ValueError:
        return None
    if str(address) in {"127.0.0.1", "::1", overlay}:
        return str(address), str(address) == overlay
    return None


def candidates(inspections, overlay, uid):
    applications = {}
    for container, raw_name, image, running, infra, labels, ports in inspections:
        if running is not True or infra is not False or not isinstance(raw_name, str) or not isinstance(image, str):
            continue
        name = raw_name.lstrip("/")
        if not NAME.fullmatch(name) or not isinstance(ports, dict):
            continue
        labels = labels if isinstance(labels, dict) else {}
        project = labels.get("io.podman.compose.project") or labels.get("com.docker.compose.project")
        service = labels.get("com.docker.compose.service") or labels.get("io.podman.compose.service") or name
        if not isinstance(service, str) or not NAME.fullmatch(service):
            continue
        project = project if isinstance(project, str) and NAME.fullmatch(project) else ""
        image_name = image.rsplit("/", 1)[-1].split(":", 1)[0]
        if INTERNAL_ROLE.search(service) or INTERNAL_ROLE.search(image_name):
            continue
        app_id = identifier(uid, "compose", project) if project else identifier(uid, "container", name)
        display = "Immich" if project == "nexora-immich" and labels.get("io.nexora.app") == "immich" else project or name
        for spec, bindings in ports.items():
            match = PORT_SPEC.fullmatch(spec)
            if not match or not isinstance(bindings, list):
                continue
            internal = number(match[1])
            if not internal or internal in RESERVED:
                continue
            for entry in bindings:
                if not isinstance(entry, dict):
                    continue
                port, binding = number(entry.get("HostPort")), entry.get("HostIp", entry.get("HostIP"))
                if not port or port in RESERVED or 18443 <= port <= 18542 or not isinstance(binding, str):
                    continue
                verified = binding_host(binding, overlay)
                if verified is None:
                    continue
                host, exposed = verified
                app = applications.setdefault(app_id, {
                    "id": app_id, "name": display, "compose_project": project, "endpoints": {},
                })
                endpoint_id = identifier(app_id, service, internal, port, binding)
                app["endpoints"][endpoint_id] = {
                    "id": endpoint_id, "host_port": port, "container_port": internal,
                    "binding": binding or "0.0.0.0", "upstream_host": host, "container_id": container,
                    "service": service, "running": True, "managed": False, "exposed": exposed,
                }
    if sum(len(app["endpoints"]) for app in applications.values()) > 96:
        raise DiscoveryError("The published web-port inventory exceeded its limit.")
    return applications.values()


def inspect_certificate(der):
    if not der or len(der) > 65536:
        return {}
    try:
        reply = subprocess.run(
            ["/usr/bin/openssl", "x509", "-inform", "DER", "-noout", "-dates",
             "-issuer", "-subject", "-nameopt", "RFC2253", "-ext", "subjectAltName"],
            input=der, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=ENVIRONMENT, timeout=2, check=True
        ).stdout.decode("utf-8", errors="replace")
    except (OSError, subprocess.SubprocessError):
        return {}
    if len(reply) > 16384:
        return {}
    details = {"fingerprint": hashlib.sha256(der).hexdigest(), "pem": ssl.DER_cert_to_PEM_cert(der)}
    for line in reply.splitlines():
        key, _, value = line.partition("=")
        if key in {"issuer", "subject"}:
            details[key] = value[:512]
        elif key in {"notBefore", "notAfter"}:
            try:
                stamp = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ssl.cert_time_to_seconds(value)))
            except ValueError:
                continue
            details["not_before" if key == "notBefore" else "not_after"] = stamp
        elif line.startswith(" ") and ("DNS:" in line or "IP Address:" in line):
            details["sans"] = [part.strip()[:253] for part in line.split(",")
                               if part.strip().startswith(("DNS:", "IP Address:"))][:32]
    return details


def sends_http_headers(connection, host, port):
    address = f"[{host}]" if ":" in host else host
    connection.sendall(f"HEAD / HTTP/1.1\r\nHost: {address}:{port}\r\nConnection: close\r\n\r\n".encode("ascii"))
    response = bytearray()
    deadline = time.monotonic() + 1.25
    while b"\r\n" not in response and len(response) < 1024:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        connection.settimeout(remaining)
        block = connection.recv(1024 - len(response))
        if not block:
            break
        response.extend(block)
    return bool(HTTP_STATUS.match(response))


def probe(endpoint):
    host, port = endpoint["upstream_host"], endpoint["host_port"]
    context = ssl.create_default_context()
    context.set_alpn_protocols(["http/1.1"])
    try:
        with socket.create_connection((host, port), timeout=1.25) as raw:
            with context.wrap_socket(raw, server_hostname=host) as secured:
                if not sends_http_headers(secured, host, port):
                    return None
                cert = inspect_certificate(secured.getpeercert(binary_form=True))
                expiry = secured.getpeercert().get("notAfter")
                nearing = expiry and ssl.cert_time_to_seconds(expiry) - time.time() <= 30 * 86400
                return endpoint | {"scheme": "https", "status": "expiring" if nearing else "external",
                                   "certificate": cert, "http_verified": True}
    except ssl.SSLCertVerificationError as error:
        status_by_code = {9: "invalid", 10: "expired", 18: "untrusted", 19: "untrusted",
                          20: "untrusted", 21: "untrusted", 27: "untrusted",
                          62: "hostname_mismatch", 64: "hostname_mismatch"}
        return endpoint | {"scheme": "https", "status": status_by_code.get(error.verify_code, "invalid"),
                           "http_verified": False}
    except ssl.SSLError as error:
        if error.reason not in {"WRONG_VERSION_NUMBER", "UNKNOWN_PROTOCOL", "HTTP_REQUEST"}:
            return None
    except (OSError, ValueError):
        # Plain HTTP servers often close after seeing a TLS ClientHello.
        pass
    try:
        with socket.create_connection((host, port), timeout=1.25) as connection:
            if sends_http_headers(connection, host, port):
                return endpoint | {"scheme": "http", "status": "unsecured", "http_verified": True}
    except OSError:
        pass
    return None


def discover(policy):
    overlay = verify_netbird(policy)
    applications = candidates(rows(policy), overlay, policy["uid"])
    jobs = [(app, endpoint) for app in applications for endpoint in app["endpoints"].values()]
    result = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        for (app, _), endpoint in zip(jobs, pool.map(probe, (item for _, item in jobs)), strict=True):
            if endpoint is None:
                continue
            entry = result.setdefault(app["id"], app | {"endpoints": []})
            entry["endpoints"].append(endpoint)
    return sorted(result.values(), key=lambda app: (app["name"].casefold(), app["id"]))
