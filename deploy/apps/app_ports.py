"""Persistent localhost port reservations for the enrolled rootless app owner."""

import errno
import json
from pathlib import Path
import re
import socket

from app_common import Blocked, lock, private_dir, read_file, require, run, save


PODMAN = "/usr/bin/podman"
PORTS = (2283, *range(2284, 2384))
SERVICE_PORTS = {2375, 2376}
JOB_ID = re.compile(r"[a-f0-9]{32}")
CONTAINER_ID = re.compile(r"[a-f0-9]{64}")


def registry(home):
    folder = Path(home) / ".local/state/nexora-apps"
    private_dir(folder)
    return folder / "ports.json"


def reservations(path):
    try:
        raw = json.loads(read_file(path))
    except FileNotFoundError:
        return {}
    require(isinstance(raw, dict) and raw.get("version") == 1, "The port registry is invalid.")
    mapping = raw.get("ports")
    require(isinstance(mapping, dict) and len(mapping) <= len(PORTS)
            and all(JOB_ID.fullmatch(job) and type(port) is int and port in PORTS
                    for job, port in mapping.items())
            and len(set(mapping.values())) == len(mapping), "The port registry is invalid.")
    return mapping


def listeners():
    ports = set()
    for protocol in ("tcp", "tcp6"):
        path = Path("/proc/net") / protocol
        try:
            with path.open(encoding="ascii") as stream:
                next(stream)
                for line in stream:
                    fields = line.split()
                    if fields[3] == "0A":
                        ports.add(int(fields[1].rsplit(":", 1)[1], 16))
        except FileNotFoundError:
            if protocol != "tcp6":
                raise Blocked("TCP listener information is unavailable.") from None
        except (IndexError, ValueError, StopIteration, OSError):
            raise Blocked("TCP listener information is unavailable.") from None
    return ports


def container_ports(exclude=None, *, loopback_only=False):
    ids = run(PODMAN, "ps", "--all", "--no-trunc", "--format", "{{.ID}}").split()
    require(len(ids) <= 512 and all(CONTAINER_ID.fullmatch(identifier) for identifier in ids),
            "Podman container port inventory is unavailable.")
    found = set()
    for offset in range(0, len(ids), 32):
        batch = ids[offset:offset + 32]
        output = run(PODMAN, "inspect", "--type", "container", "--format",
                     '{{.ID}} {{json .HostConfig.PortBindings}}', *batch)
        require(len(output) <= 2 ** 20, "Podman port inventory is too large.")
        observed = set()
        for line in output.splitlines():
            identifier, separator, raw = line.partition(" ")
            require(separator and identifier in batch and identifier not in observed,
                    "Podman container port inventory changed.")
            observed.add(identifier)
            try:
                bindings = json.loads(raw)
            except ValueError:
                raise Blocked("Podman returned invalid port mappings.") from None
            if bindings is None or identifier == exclude:
                continue
            require(isinstance(bindings, dict), "Podman returned invalid port mappings.")
            for container_port, points in bindings.items():
                if not container_port.endswith("/tcp") or points is None:
                    continue
                require(isinstance(points, list), "Podman returned invalid port mappings.")
                for point in points:
                    host_port = point.get("HostPort") if isinstance(point, dict) else None
                    require(isinstance(host_port, str) and re.fullmatch(r"[0-9]{1,5}", host_port),
                            "Podman returned an ambiguous host port.")
                    if loopback_only and point.get("HostIp", "") not in {
                        "", "0.0.0.0", "127.0.0.1", "::", "::ffff:127.0.0.1"
                    }:
                        continue
                    found.add(int(host_port))
        require(observed == set(batch), "Podman container port inventory changed.")
    return found


def available(port):
    # Probe the exact address in the reviewed Compose file. A NetBird HTTPS
    # listener or an IPv6-only socket can use the same number independently.
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as guard:
            guard.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            guard.bind(("127.0.0.1", port))
            guard.listen(1)
        return True
    except OSError as exc:
        if exc.errno == errno.EADDRINUSE:
            return False
        raise Blocked("The server could not test the Immich loopback address.") from None


def busy_message(port):
    endpoint = f"127.0.0.1:{port}"
    try:
        output = run("/usr/bin/ss", "-H", "-ltnp", f"sport = :{port}")
        owners = {name for line in output.splitlines() if len(line.split()) > 3
                  and line.split()[3] in {endpoint, f"0.0.0.0:{port}", f"*:{port}", f"[::]:{port}"}
                  for name in re.findall(r'\("([A-Za-z0-9_.-]{1,40})",pid=', line)}
    except Blocked:
        owners = set()
    owner = f" ({', '.join(sorted(owners))})" if owners else ""
    return f"The Immich port is busy at {endpoint}{owner}. An unrelated service may be using this address. Review its published port, then retry; Nexora keeps your saved address."


def pick(mapping):
    used = set(mapping.values()) | SERVICE_PORTS | listeners() | container_ports()
    for port in PORTS:
        if port not in used and available(port):
            return port
    raise Blocked("No Immich application port is available. Free a permitted port and retry.")


def preview(home):
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        return pick(reservations(path))


def reserve(home, job_id):
    require(isinstance(job_id, str) and JOB_ID.fullmatch(job_id), "Invalid application port reservation ID.")
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        mapping = reservations(path)
        if job_id not in mapping:
            mapping[job_id] = pick(mapping)
            save(path, {"version": 1, "ports": mapping})
        return mapping[job_id]


def check(home, job_id, port, own_container=False, *, repair_missing=False):
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        mapping = reservations(path)
        require(type(port) is int and port in PORTS and JOB_ID.fullmatch(job_id)
                and (mapping.get(job_id) == port or
                     repair_missing and job_id not in mapping and port not in mapping.values()),
                "The saved Immich port reservation changed.")
        require(own_container is False or isinstance(own_container, str) and CONTAINER_ID.fullmatch(own_container),
                "The existing Immich container identity is unavailable.")
        require(port not in container_ports(own_container or None, loopback_only=True) | SERVICE_PORTS,
                f"Another Podman container or host service reserves 127.0.0.1:{port}. Review its published ports in Podman.")
        if not available(port):
            if not own_container:
                raise Blocked(busy_message(port))
            running = run(PODMAN, "inspect", "--type", "container", "--format", "{{.State.Running}}",
                          own_container)
            binding = run(PODMAN, "port", own_container, "2283/tcp") if running == "true" else ""
            if binding != f"127.0.0.1:{port}":
                raise Blocked(busy_message(port))
        if job_id not in mapping:
            mapping[job_id] = port
            save(path, {"version": 1, "ports": mapping})


def reconcile(home, job_id, port):
    """Use only after verifying the sole durable Immich deployment and its project."""
    require(JOB_ID.fullmatch(job_id) and type(port) is int and port in PORTS and port not in SERVICE_PORTS,
            "The verified deployment has an unsupported port assignment.")
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        mapping = reservations(path)
        revised = {owner: assigned for owner, assigned in mapping.items() if assigned != port}
        revised[job_id] = port
        if mapping != revised:
            save(path, {"version": 1, "ports": revised})


def release(home, job_id, port, *, strict=False):
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        mapping = reservations(path)
        if strict:
            require(mapping.get(job_id, port) == port, "The cancelled installation’s port reservation changed.")
        if mapping.get(job_id) == port:
            del mapping[job_id]
            save(path, {"version": 1, "ports": mapping})
