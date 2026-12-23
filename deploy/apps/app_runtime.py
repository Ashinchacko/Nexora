"""Bounded checks and fixed local Podman/systemd operations for Immich."""
from http.client import HTTPConnection, HTTPSConnection, HTTPException
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import socket
import ssl
import subprocess
import time
import sys
from urllib.parse import urlsplit

from app_common import Blocked, atomic_write, require, run
import app_ports
import immich

ENTRY = "/usr/local/bin/nexora-apps"
INSTALL = "nexora-immich-install.service"
SERVICE = "nexora-immich.service"
PODMAN = "/usr/bin/podman"
SYSTEMCTL = ("/usr/bin/systemctl", "--user")
X86_V2 = {"cx16", "lahf_lm", "popcnt", "pni", "ssse3", "sse4_1", "sse4_2"}


def check(checks, name, ok, message, required=True):
    checks.append(dict(name=name, ok=bool(ok), message=message, required=required))


def hardware(checks):
    arch = platform.machine()
    check(checks, "Architecture", arch in {"x86_64", "aarch64"} and sys.maxsize > 2**32,
          f"{arch} · requires 64-bit AMD64 or ARM64")
    cpus = os.sched_getaffinity(0)
    cores = set()
    for cpu in cpus:
        topology = Path(f"/sys/devices/system/cpu/cpu{cpu}/topology")
        cores.add((topology / "core_cpus_list").read_text().strip())
    check(checks, "CPU", len(cores) >= 2, f"{len(cores)} cores · 2 required")
    check(checks, "CPU recommendation", len(cores) >= 4, "4 cores recommended", False)
    ram = int(re.search(r"^MemTotal:\s+(\d+)", Path("/proc/meminfo").read_text(), re.M)[1]) * 1024
    check(checks, "Memory", ram >= 6_000_000_000, f"{ram/1e9:.1f} GB · 6 GB required")
    check(checks, "Memory recommendation", ram >= 8_000_000_000, "8 GB recommended", False)
    flags = re.findall(r"^flags\s*:\s*(.*)$", Path("/proc/cpuinfo").read_text(), re.M)
    return arch == "aarch64" or (arch == "x86_64" and bool(flags)
                                and all(X86_V2.issubset(line.split()) for line in flags))


def prerequisites(user):
    require(run("/usr/bin/loginctl", "show-user", user, "-p", "Linger", "--value") == "yes",
            "Enable linger for the paired Linux account.")
    run(*SYSTEMCTL, "show-environment", output=subprocess.DEVNULL)
    require(run(PODMAN, "info", "--format", "{{.Host.Security.Rootless}}") == "true",
            "Discover requires rootless Podman.")
    version = run(PODMAN, "compose", "version")
    provider = re.search(r"(?m)^podman-compose version (\d+)\.(\d+)\.(\d+)", version)
    require(provider is not None and tuple(map(int, provider.groups())) >= (1, 6, 0),
            "Install podman-compose 1.6.0 or newer for guarded bind mounts.")


class Unmanaged(Blocked):
    """A different stack must never be adopted or changed by this worker."""


def containers(job_id=""):
    rows = json.loads(run(PODMAN, "ps", "--all", "--no-trunc", "--format", "json"))
    found = {}
    for row in rows:
        labels = row.get("Labels") or {}
        names = set(row["Names"] or [])
        ours = names.intersection(immich.CONTAINERS.values())
        projects = {labels[key] for key in ("io.podman.compose.project", "com.docker.compose.project") if labels.get(key)}
        related = (ours or labels.get("io.nexora.app") == "immich"
                   or immich.PROJECT_NAME in projects
                   or "immich-app/immich-server" in (row.get("Image") or ""))
        if not related:
            continue
        if not (job_id and len(ours) == 1 and projects == {immich.PROJECT_NAME}
                and labels.get("io.nexora.installation") == job_id
                and labels.get("io.nexora.app") == "immich"):
            raise Unmanaged("An existing Immich deployment needs manual configuration. No changes made.")
        name = ours.pop()
        identifier = row.get("Id") or row.get("ID", "")
        require(name not in found and re.fullmatch("[a-f0-9]{64}", identifier),
                "Ambiguous Immich container identity.")
        found[name] = identifier
    return found


def compose(project, *args):
    try:
        run(PODMAN, "compose", "-p", immich.PROJECT_NAME, "-f", "compose.yaml", *args,
            timeout=3600, cwd=project, output=subprocess.DEVNULL)
    except Blocked:
        messages = {
            "config": "The installed Podman Compose provider rejected the reviewed configuration.",
            "pull": "The required images could not be downloaded. Check registry access and free image storage.",
            "up": "Podman could not start the stack. Check the port, rootless networking and directory access.",
            "stop": "Podman could not stop the recorded Immich stack.",
            "down": "Podman could not remove the recorded Immich stack.",
        }
        raise Blocked(messages.get(args[0], "Podman Compose did not complete the requested stage.")) from None


def ping(conn):
    try:
        conn.request("GET", "/api/server/ping")
        response = conn.getresponse()
        return response.status == 200 and json.loads(response.read(4096)).get("res") == "pong"
    except (HTTPException, OSError, ValueError, AttributeError):
        return False
    finally:
        conn.close()

def server_version(port):
    conn = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request("GET", "/api/server/version")
        response = conn.getresponse()
        if response.status == 200:
            body = json.loads(response.read(4096))
            result = tuple(body[name] for name in ("major", "minor", "patch"))
            if all(type(number) is int and 0 <= number < 1000000 for number in result):
                return result
    except (HTTPException, OSError, ValueError, KeyError, TypeError):
        pass
    finally:
        conn.close()
    return None


def stopped(current):
    if not current:
        return False
    states = run(PODMAN, "inspect", "--type", "container", "--format",
                 "{{.State.Status}}", *current.values()).splitlines()
    return len(states) == len(current) and all(s in {"stopped", "exited"} for s in states)


def port_released(port):
    return app_ports.available(port)


def cleanup_stopped(job_id, current):
    # Podman resolves its own runtime state by exact container IDs. A
    # listener's process name alone never establishes ownership.
    if current:
        require(containers(job_id) == current and stopped(current),
                "The verified Immich containers have not finished stopping.")
        run(PODMAN, "container", "cleanup", *current.values(), timeout=25)


def wait_stopped(job_id, current, port):
    deadline = time.monotonic() + 25
    cleaned = False
    while True:
        require(containers(job_id) == current, "The Immich container identities changed while stopping.")
        exited = stopped(current)
        if exited and (port is None or port_released(port)):
            return
        if exited and not cleaned:
            cleanup_stopped(job_id, current)
            cleaned = True
        if time.monotonic() >= deadline:
            raise Blocked(app_ports.busy_message(port) if exited else "The Immich containers did not finish stopping.")
        time.sleep(0.5)


def healthy(job, current):
    config = job["config"]
    expected = {immich.CONTAINERS[s] for s in immich.services(config["ml"])}
    if set(current) != expected:
        return False
    # Avoid raw inspection output containing .env and other sensitive details.
    running = run(PODMAN, "ps", "--no-trunc", "--filter", "status=running",
                  "--filter", "health=healthy", "--format", "{{.ID}}").splitlines()
    if not set(current.values()).issubset(running):
        return False
    port = config["port"]
    bound = run(PODMAN, "port", current[immich.CONTAINERS["immich-server"]], "2283/tcp")
    return bound == f"127.0.0.1:{port}" and ping(HTTPConnection("127.0.0.1", port, timeout=3))


def wait_healthy(job):
    end = time.monotonic() + 300
    while time.monotonic() < end:
        current = containers(job["jobId"])
        if healthy(job, current):
            return current
        time.sleep(3)
    current = containers(job["jobId"])
    database = current.get(immich.CONTAINERS["database"])
    if database and run(PODMAN, "inspect", "--type", "container", "--format",
                        "{{.State.Health.Status}}", database) != "healthy":
        raise Blocked("PostgreSQL did not become healthy. Check database directory access and the Podman account's UID mappings.")
    raise Blocked("Immich did not pass the container health and loopback checks. Review the server and cache containers in Podman.")


def verify_binds(config, current, paths):
    targets = {"immich-server": ("/data", paths["media"]),
               "database": ("/var/lib/postgresql/data", paths["database"])}
    if config["ml"]:
        targets["immich-machine-learning"] = ("/cache", paths["model_cache"])
    for service, (target, source) in targets.items():
        output = run(PODMAN, "inspect", "--type", "container", "--format",
                     "{{json .Mounts}}", current[immich.CONTAINERS[service]])
        mounts = json.loads(output)
        require(isinstance(mounts, list) and sum(
            item.get("Type") == "bind" and item.get("Source") == str(source)
            and item.get("Destination") == target and item.get("RW") is True
            for item in mounts
        ) == 1, "Immich's persistent container storage did not match the selected drive.")


def access(policy):
    """Require explicit restriction, normal TLS trust, pinned overlay route and a fresh ping."""
    try:
        url = policy.get("url", "")
        parts = urlsplit(url)
        address = ipaddress.IPv4Address(policy["netbird_ip"])
        if (policy.get("first_run_restricted") is not True or not parts.hostname
                or address not in ipaddress.IPv4Network("100.64.0.0/10")
                or not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[1-9][0-9]{0,4})?/?", url)):
            return ""
        port = parts.port or 443
        resolved = socket.getaddrinfo(parts.hostname, port, type=socket.SOCK_STREAM)
        if {row[4][0] for row in resolved} != {str(address)}:
            return ""
        # Connect to the approved address once, retaining TLS SNI and hostname verification.
        conn = HTTPSConnection(parts.hostname, port, timeout=4, context=ssl.create_default_context())
        conn._create_connection = lambda *_a, **_k: socket.create_connection((str(address), port), timeout=4)
        return url if ping(conn) else ""
    except (OSError, ValueError, KeyError, TypeError):
        return ""


def unit_files():
    base = f"""[Unit]
Description=Nexora Immich guarded startup

[Service]
Type=oneshot
UMask=0077
ExecStart={ENTRY} autostart
TimeoutStartSec=70min
RemainAfterExit=yes

[Install]
WantedBy=default.target
"""
    return {SERVICE: base}


def enable(home):
    folder = home / ".config/systemd/user"
    require(folder.resolve() == folder, "Review the user systemd directory.")
    folder.mkdir(parents=True, exist_ok=True)
    for name, text in unit_files().items():
        path = folder / name
        if os.path.lexists(path):
            require(not path.is_symlink() and path.is_file() and path.read_text() == text,
                    "A conflicting user unit already exists. Review the host configuration.")
        else:
            atomic_write(path, text)
    run(*SYSTEMCTL, "daemon-reload")
    run(*SYSTEMCTL, "enable", SERVICE)
    require(run(*SYSTEMCTL, "is-enabled", SERVICE) == "enabled", "Enable guarded Immich startup.")


def disable(home):
    path = home / ".config/systemd/user" / SERVICE
    require(path.resolve() == path and path.is_file() and path.read_text() == unit_files()[SERVICE],
            "The recorded Immich startup unit changed. Review it before removing the app.")
    run(*SYSTEMCTL, "disable", SERVICE)
    require(run(*SYSTEMCTL, "show", "--property=UnitFileState", "--value", SERVICE) == "disabled",
            "Guarded Immich startup could not be disabled.")
