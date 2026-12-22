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


def container_ports(exclude=None):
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
                    found.add(int(host_port))
        require(observed == set(batch), "Podman container port inventory changed.")
    return found


def available(port):
    guards = []
    try:
        for family, endpoint in ((socket.AF_INET, "127.0.0.1"), (socket.AF_INET6, "::1")):
            try:
                guard = socket.socket(family, socket.SOCK_STREAM)
            except OSError as exc:
                if family == socket.AF_INET6 and exc.errno in {errno.EPROTONOSUPPORT, errno.EAFNOSUPPORT}:
                    continue
                return False
            guards.append(guard)
            # An accepted connection can outlive the listener in TIME_WAIT after Compose stops.
            # Check whether a new listener can take the address, as the Podman forwarder does.
            guard.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if family == socket.AF_INET6:
                guard.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            try:
                guard.bind((endpoint, port))
                guard.listen(1)
            except OSError as exc:
                if family == socket.AF_INET6 and exc.errno == errno.EADDRNOTAVAIL:
                    continue
                return False
        return True
    finally:
        for guard in guards:
            guard.close()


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


def check(home, job_id, port, own_container=False):
    path = registry(home)
    with lock(path.with_suffix(".lock"), wait=True):
        require(type(port) is int and reservations(path).get(job_id) == port,
                "The saved Immich port reservation changed.")
        require(own_container is False or isinstance(own_container, str) and CONTAINER_ID.fullmatch(own_container),
                "The existing Immich container identity is unavailable.")
        occupied = port in listeners()
        require(port not in container_ports(own_container or None) | SERVICE_PORTS,
                "The reserved Immich port is configured for another service.")
        if occupied and own_container:
            running = run(PODMAN, "inspect", "--type", "container", "--format", "{{.State.Running}}",
                          own_container)
            binding = run(PODMAN, "port", own_container, "2283/tcp") if running == "true" else ""
            require(binding == f"127.0.0.1:{port}", "The reserved Immich port is busy.")
        else:
            require(not occupied and available(port), "The reserved Immich port is busy.")
