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
        if labels.get("io.nexora.temporary") == "storage-check" and labels.get("io.nexora.installation") == job_id:
            continue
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


def stop_install_worker(job_id):
    state = run(*SYSTEMCTL, "show", "--property=ActiveState", "--value", INSTALL)
    if state in {"inactive", "failed"}:
        return
    command = run(*SYSTEMCTL, "show", "--property=ExecStart", "--value", INSTALL)
    require(f"path={ENTRY} ;" in command and f"argv[]={ENTRY} work {job_id} ;" in command,
            "The active installation worker does not match the cancelled job.")
    run(*SYSTEMCTL, "stop", INSTALL, timeout=45)
    require(run(*SYSTEMCTL, "show", "--property=ActiveState", "--value", INSTALL) in {"inactive", "failed"},
            "The cancelled installation worker has not stopped.")


def labelled_resources(resource, job_id):
    flags = ("--no-trunc",) if resource == "network" else ()
    rows = json.loads(run(PODMAN, resource, "ls", *flags, "--format", "json"))
    result = []
    for row in rows or []:
        labels = row.get("Labels") or row.get("labels") or {}
        if labels.get("io.nexora.installation") != job_id or labels.get("io.nexora.app") != "immich":
            continue
        identifier = ((row.get("ID") or row.get("id")) if resource == "network"
                      else (row.get("Name") or row.get("name")))
        require(isinstance(identifier, str) and re.fullmatch(
            "[a-f0-9]{64}" if resource == "network" else "[A-Za-z0-9][A-Za-z0-9_.-]{0,127}", identifier),
            "A dedicated installation resource has an unexpected identity.")
        result.append(identifier)
    return result


def cancelled_probes(job_id):
    rows = json.loads(run(PODMAN, "ps", "--all", "--no-trunc", "--format", "json",
                          "--filter", f"label=io.nexora.installation={job_id}",
                          "--filter", "label=io.nexora.temporary=storage-check"))
    probes = []
    for row in rows or []:
        labels = row.get("Labels") or {}
        if labels.get("io.nexora.installation") != job_id or labels.get("io.nexora.temporary") != "storage-check":
            continue
        identifier = row.get("Id") or row.get("ID", "")
        require(re.fullmatch("[a-f0-9]{64}", identifier), "A cancelled storage probe has an unexpected identity.")
        probes.append(identifier)
    return probes


def remove_cancelled(job_id):
    probes = cancelled_probes(job_id)
    if probes:
        # These specifically labelled, disposable probes have no shared or
        # anonymous volumes and can be stopped by removing their exact IDs.
        run(PODMAN, "container", "rm", "--ignore", "--force", "--time", "2", *probes, timeout=25)
    require(not cancelled_probes(job_id), "Some cancelled storage probes remain.")
    current = containers(job_id)
    if current:
        # Compose records the web container as a dependent of its backing
        # services. Remove it first, then remove each verified dependency by ID.
        names = ("immich-server", "immich-machine-learning", "redis", "database")
        for name in (immich.CONTAINERS[key] for key in names):
            if name not in current:
                continue
            require(containers(job_id) == current, "The cancelled installation's container identities changed.")
            identifier = current[name]
            state = run(PODMAN, "inspect", "--type", "container", "--format", "{{.State.Running}}", identifier)
            require(state in {"true", "false"}, "Could not verify the cancelled installation's container state.")
            if state == "true":
                run(PODMAN, "container", "stop", "--time", "10", identifier, timeout=35)
            # --volumes includes only anonymous container volumes, not named or bind mounts.
            run(PODMAN, "container", "rm", "--volumes", identifier, timeout=35)
            del current[name]
    require(not containers(job_id), "Some cancelled installation containers remain.")
    for resource in ("volume", "network"):
        resources = labelled_resources(resource, job_id)
        if resources:
            run(PODMAN, resource, "rm", *resources, timeout=35)
        require(not labelled_resources(resource, job_id), f"Some dedicated installation {resource}s remain.")


def compose(project, *args):
    try:
        run(PODMAN, "compose", "-p", immich.PROJECT_NAME, "-f", "compose.yaml", *args,
            timeout=3600 if args[0] == "pull" else 180 if args[0] == "up" else 90, cwd=project, output=subprocess.DEVNULL)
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


DEPENDENCY_CHECKS = {
    "database": ("PostgreSQL", ("pg_isready", "-h", "127.0.0.1", "-p", "5432", "-q"), ""),
    "redis": ("Valkey", ("redis-cli", "ping"), "PONG"),
    "immich-machine-learning": ("Machine learning", ("python3", "-c",
        "import urllib.request; print(urllib.request.urlopen('http://127.0.0.1:3003/ping', timeout=2).read().decode())"), "pong"),
}


def dependency_ready(service, identifier):
    _, command, expected = DEPENDENCY_CHECKS[service]
    try:
        return run(PODMAN, "exec", identifier, *command, timeout=5) == expected
    except Blocked:
        return False


def healthy(job, current):
    config = job["config"]
    expected = {immich.CONTAINERS[s] for s in immich.services(config["ml"])}
    if set(current) != expected:
        return False
    # Some OCI image imports omit the image's built-in healthcheck.
    # Honor configured checks and prove dependency access when absent.
    running = set(run(PODMAN, "ps", "--no-trunc", "--filter", "status=running",
                      "--format", "{{.ID}}").splitlines())
    if not set(current.values()).issubset(running):
        return False
    states = run(PODMAN, "inspect", "--type", "container", "--format",
                 "{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}", *current.values()).split("\n")
    if len(states) != len(current):
        return False
    checks = dict(zip(current, states))
    for service in immich.services(config["ml"]):
        name = immich.CONTAINERS[service]
        if checks[name] not in {"healthy", "none", ""}:
            return False
        if checks[name] != "healthy" and service in DEPENDENCY_CHECKS and not dependency_ready(service, current[name]):
            return False
    port = config["port"]
    bound = run(PODMAN, "port", current[immich.CONTAINERS["immich-server"]], "2283/tcp")
    return bound == f"127.0.0.1:{port}" and ping(HTTPConnection("127.0.0.1", port, timeout=3))


def start_stack(project, job):
    # The upstream Compose file orders container starts, but PostgreSQL
    # initializes its cluster before accepting TCP clients.
    compose(project, "up", "-d", "--no-recreate", "database", "redis")
    pending = {"database", "redis"}
    deadline = time.monotonic() + 90
    while pending:
        current = containers(job["jobId"])
        for service in tuple(pending):
            label = DEPENDENCY_CHECKS[service][0]
            identifier = current.get(immich.CONTAINERS[service])
            require(identifier, f"{label} container is missing after startup.")
            state = run(PODMAN, "inspect", "--type", "container", "--format", "{{.State.Status}}", identifier)
            require(state == "running", f"{label} stopped during startup. Check the container and its storage access.")
            if dependency_ready(service, identifier):
                pending.remove(service)
        if pending:
            require(time.monotonic() < deadline,
                    f"{', '.join(DEPENDENCY_CHECKS[service][0] for service in sorted(pending))} did not become ready. "
                    "Review the service status in Podman and retry.")
            time.sleep(1)
    compose(project, "up", "-d", "--no-recreate")


def wait_healthy(job):
    end = time.monotonic() + 300
    while time.monotonic() < end:
        current = containers(job["jobId"])
        if healthy(job, current):
            return current
        if current:
            # Guarded deployments use restart: no. A terminal service state
            # cannot spontaneously heal during this attempt.
            states = run(PODMAN, "inspect", "--type", "container", "--format",
                         "{{.State.Status}}", *current.values()).splitlines()
            if len(states) == len(current):
                for name, state in zip(current, states):
                    if state not in {"stopped", "exited", "dead"}:
                        continue
                    if name == immich.CONTAINERS["database"]:
                        raise Blocked("PostgreSQL stopped during startup. Check the database service and its storage access.")
                    raise Blocked("An Immich service stopped during startup. Review its status in Podman.")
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


def owned_unit_text(job_id):
    require(re.fullmatch("[a-f0-9]{32}", job_id), "Invalid application installation identifier.")
    return "# Nexora installation " + job_id + "\n" + unit_files()[SERVICE]


def enable(home, job_id):
    folder = home / ".config/systemd/user"
    require(folder.resolve() == folder, "Review the user systemd directory.")
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / SERVICE
    tagged = owned_unit_text(job_id)
    if os.path.lexists(path):
        require(not path.is_symlink() and path.is_file()
                and path.read_text() in {unit_files()[SERVICE], tagged},
                "A conflicting user unit already exists. Review the host configuration.")
    else:
        atomic_write(path, tagged)
    run(*SYSTEMCTL, "daemon-reload")
    run(*SYSTEMCTL, "enable", SERVICE)
    require(run(*SYSTEMCTL, "is-enabled", SERVICE) == "enabled", "Enable guarded Immich startup.")


def disable(home):
    path = home / ".config/systemd/user" / SERVICE
    require(path.resolve() == path and path.is_file(),
            "The recorded Immich startup unit changed. Review it before removing the app.")
    content = path.read_text()
    marker, _, untagged = content.partition("\n")
    require(content == unit_files()[SERVICE] or re.fullmatch("# Nexora installation [a-f0-9]{32}", marker)
            and untagged == unit_files()[SERVICE],
            "The recorded Immich startup unit changed. Review it before removing the app.")
    run(*SYSTEMCTL, "disable", SERVICE)
    require(run(*SYSTEMCTL, "show", "--property=UnitFileState", "--value", SERVICE) == "disabled",
            "Guarded Immich startup could not be disabled.")


def remove_owned_startup(home, job_id):
    path = home / ".config/systemd/user" / SERVICE
    if not path.resolve() == path or not path.is_file() or path.read_text() != owned_unit_text(job_id):
        return
    # A tagged unit could have been created just before the worker was killed,
    # leaving no completed registration record. Older and foreign units stay.
    witness = path.lstat()
    disable(home)
    require(os.path.samestat(witness, path.lstat()) and path.read_text() == owned_unit_text(job_id),
            "The dedicated startup unit changed during cleanup.")
    path.unlink()
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)
    run(*SYSTEMCTL, "daemon-reload")
