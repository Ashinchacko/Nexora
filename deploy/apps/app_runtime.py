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

from app_common import Blocked, CommandFailure, atomic_write, require, run, safe_diagnostic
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


def operation_unit(operation_id):
    require(isinstance(operation_id, str) and re.fullmatch("[a-f0-9]{32}", operation_id),
            "The deployment operation ID is invalid.")
    return f"nexora-immich-operation-{operation_id}.service"


def deployment_unit(job):
    unit = job.get("unit", INSTALL)
    require(unit in {INSTALL, SERVICE} or unit == operation_unit(job.get("operationId")),
            "The saved deployment worker does not match its operation ID.")
    return unit


def work_arguments(job):
    unit = deployment_unit(job)
    require(unit != SERVICE, "Automatic startup uses a different worker command.")
    arguments = ["work", job["jobId"]]
    if unit != INSTALL:
        arguments.append(job["operationId"])
    return arguments


def stop_install_worker(job):
    unit = deployment_unit(job)
    arguments = " ".join(work_arguments(job))
    state = run(*SYSTEMCTL, "show", "--property=ActiveState", "--value", unit)
    if state in {"inactive", "failed"}:
        return
    command = run(*SYSTEMCTL, "show", "--property=ExecStart", "--value", unit)
    require(f"path={ENTRY} ;" in command and f"argv[]={ENTRY} {arguments} ;" in command,
            "The active installation worker does not match the cancelled job.")
    run(*SYSTEMCTL, "stop", unit, timeout=45)
    require(run(*SYSTEMCTL, "show", "--property=ActiveState", "--value", unit) in {"inactive", "failed"},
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


def cancelled_pod(current, witness=None):
    if not current and witness is None:
        return None
    name = f"pod_{immich.PROJECT_NAME}"
    pods = json.loads(run(PODMAN, "pod", "ps", "--no-trunc", "--filter", f"name=^{name}$", "--format", "json"))
    matches = [row for row in pods or [] if row.get("Name") == name]
    if not matches:
        return None
    require(len(matches) == 1, "The cancelled installation's Compose pod is ambiguous.")
    pod = matches[0]
    identifier = pod.get("Id") or pod.get("ID", "")
    require(re.fullmatch("[a-f0-9]{64}", identifier) and (witness is None or witness == identifier),
            "The cancelled installation's Compose pod changed.")
    members = json.loads(run(PODMAN, "pod", "inspect", "--format", "{{json .Containers}}", identifier))
    require({member["Id"] for member in members or []} == set(current.values()),
            "The Compose pod contains unrelated containers. It was preserved.")
    return identifier


def remove_cancelled(job_id, pod_witness=None, remember_pod=lambda _: None):
    probes = cancelled_probes(job_id)
    if probes:
        # These specifically labelled, disposable probes have no shared or
        # anonymous volumes and can be stopped by removing their exact IDs.
        run(PODMAN, "container", "rm", "--ignore", "--force", "--time", "2", *probes, timeout=25)
    require(not cancelled_probes(job_id), "Some cancelled storage probes remain.")
    current = containers(job_id)
    pod = cancelled_pod(current, pod_witness)
    if pod and pod != pod_witness:
        remember_pod(pod)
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
    if pod and cancelled_pod({}, pod):
        run(PODMAN, "pod", "rm", pod, timeout=35)
    for resource in ("volume", "network"):
        resources = labelled_resources(resource, job_id)
        if resources:
            run(PODMAN, resource, "rm", *resources, timeout=35)
        require(not labelled_resources(resource, job_id), f"Some dedicated installation {resource}s remain.")


def compose(project, *args):
    try:
        run(PODMAN, "compose", "-p", immich.PROJECT_NAME, "-f", "compose.yaml", *args,
            timeout=3600 if args[0] == "pull" else 180 if args[0] == "up" else 90, cwd=project, output=subprocess.DEVNULL)
    except CommandFailure as exc:
        messages = {
            "config": "The installed Podman Compose provider rejected the reviewed configuration.",
            "pull": "The required images could not be downloaded. Check registry access and free image storage.",
            "up": "Podman could not start the stack. Check the port, rootless networking and directory access.",
            "stop": "Podman could not stop the recorded Immich stack.",
            "down": "Podman could not remove the recorded Immich stack.",
        }
        raise CommandFailure(f"Podman Compose {args[0]}", status=exc.status, timeout=exc.timeout,
                             detail=exc.detail, message=messages.get(args[0])) from None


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
    "database": ("PostgreSQL", ("pg_isready", "-h", "127.0.0.1", "-p", "5432",
                                "-U", "postgres", "-d", "postgres", "-q"), ""),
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
            if state != "running":
                raise service_failure(label, identifier, "stopped during startup")
            if dependency_ready(service, identifier):
                pending.remove(service)
        if pending:
            if time.monotonic() >= deadline:
                service = min(pending)
                raise service_failure(DEPENDENCY_CHECKS[service][0], current[immich.CONTAINERS[service]],
                                      "did not become ready")
            time.sleep(1)
    compose(project, "up", "-d", "--no-recreate")


def service_failure(label, identifier, reason):
    status = run(PODMAN, "inspect", "--type", "container", "--format",
                 "{{.State.Status}} (exit {{.State.ExitCode}})", identifier)
    try:
        logs = safe_diagnostic(run(PODMAN, "logs", "--tail", "40", identifier, include_stderr=True))
    except CommandFailure as exc:
        logs = exc.diagnostic
    problem = " Check the verified storage ownership and UID mappings." if "permission denied" in logs else ""
    detail = f" Recent log signals: {logs}." if logs else ""
    return Blocked(f"{label} {reason}. Container: {status}.{problem}{detail}")


def internal_web_healthy(identifier):
    try:
        return run(PODMAN, "exec", identifier, "node", "-e",
                   "fetch('http://127.0.0.1:2283/api/server/ping',{signal:AbortSignal.timeout(3000)})"
                   ".then(async r=>{if(!r.ok||(await r.json()).res!=='pong')process.exitCode=1;else console.log('pong')})"
                   ".catch(()=>{process.exitCode=1})", timeout=7) == "pong"
    except CommandFailure:
        return False


def restore_loopback(job, current, verify_storage=None):
    web = current.get(immich.CONTAINERS["immich-server"])
    port = job["config"]["port"]
    if not web or not app_ports.available(port) or not internal_web_healthy(web):
        return False
    require(run(PODMAN, "port", web, "2283/tcp") == f"127.0.0.1:{port}",
            "Immich is serving internally, but its Podman port mapping differs from the reserved loopback address.")
    if verify_storage:
        verify_storage(current)
    require(containers(job["jobId"]) == current, "The Immich containers changed during network verification.")
    # Restart only the verified web container to rebuild its rootless port
    # forward. The database and all bind mounts stay in place.
    run(PODMAN, "container", "stop", "--time", "10", web, timeout=35)
    run(PODMAN, "container", "cleanup", web, timeout=25)
    require(app_ports.available(port), app_ports.busy_message(port))
    run(PODMAN, "container", "start", web, timeout=45)
    return True


def wait_healthy(job, verify_storage=None):
    end = time.monotonic() + 300
    repaired = False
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
                    label = "PostgreSQL" if name == immich.CONTAINERS["database"] else name
                    raise service_failure(label, current[name], "stopped during startup")
            if not repaired and restore_loopback(job, current, verify_storage):
                repaired = True
                continue
        time.sleep(3)
    current = containers(job["jobId"])
    for service in immich.services(job["config"]["ml"]):
        name = immich.CONTAINERS[service]
        identifier = current.get(name)
        require(identifier, f"{name} is missing from the verified Compose project.")
        health = run(PODMAN, "inspect", "--type", "container", "--format",
                     "{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}", identifier)
        label = DEPENDENCY_CHECKS.get(service, ("Immich web service",))[0]
        if health not in {"healthy", "none", ""} or (
            health != "healthy" and service in DEPENDENCY_CHECKS and not dependency_ready(service, identifier)
        ):
            raise service_failure(label, identifier, "did not pass its readiness check")
    web = current[immich.CONTAINERS["immich-server"]]
    port = job["config"]["port"]
    if internal_web_healthy(web):
        raise Blocked(f"Immich responded inside its container, but the reserved host endpoint 127.0.0.1:{port} "
                      "did not return a valid API response. Check the rootless port forward.")
    raise service_failure("Immich web service", web, "did not return a valid API response")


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
